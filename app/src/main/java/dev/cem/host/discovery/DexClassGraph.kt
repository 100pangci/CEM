package dev.cem.host.discovery

import java.io.File
import java.util.zip.ZipFile

/**
 * Bounded, on-demand DEX class graph used by structural anchor discovery.
 *
 * Only class headers are indexed eagerly (name, superclass, interfaces, flags). Member lists are
 * decoded lazily for the small set of candidate classes and cached in a bounded LRU, so a full
 * Chrome install is never materialized as millions of objects. Every read is bounds-checked
 * against the archive entry and DEX header; malformed input degrades to "class missing", never
 * to an out-of-bounds read. The parser never executes DEX bytecode and never loads host classes.
 */
internal class DexClassGraph private constructor(
    private val sources: List<DexSource>,
    private val classIndex: Map<String, ClassGraph.Header>,
    private val declaredInterfaces: Map<String, List<String>>,
    private val classDataOffsets: Map<String, Pair<Int, Int>>,
    private val memberCache: BoundedMemberCache,
    val warnings: List<String>,
) : ClassGraph {
    private data class DexMembers(
        val fields: List<ClassGraph.Field>,
        val methods: List<ClassGraph.Method>,
        /** `code_off` for each method, 0 when abstract/native. Aligned with [methods]. */
        val codeOffsets: List<Int>,
    )

    private class DexSource(
        val bytes: ByteArray,
        val end: Int,
        val strings: List<String?>,
        val fields: List<FieldId>,
        val methods: List<MethodId>,
    )

    private class Proto(val ret: String, val params: List<String>)

    private class FieldId(val owner: String, val type: String, val name: String)

    private class MethodId(val owner: String, val proto: Proto, val name: String)

    /** Bounded cache: discovery touches only tens of classes; 512 covers hierarchy walks. */
    private class BoundedMemberCache(private val maxEntries: Int = 512) {
        private val entries = object : LinkedHashMap<String, DexMembers>(maxEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DexMembers>?): Boolean =
                size > maxEntries
        }

        @Synchronized
        fun get(key: String): DexMembers? = entries[key]

        @Synchronized
        fun put(key: String, value: DexMembers) {
            entries[key] = value
        }
    }

    override fun header(name: String): ClassGraph.Header? = classIndex[name]

    override fun headers(): Collection<ClassGraph.Header> = classIndex.values

    override fun fields(name: String): List<ClassGraph.Field> = members(name)?.fields.orEmpty()

    override fun methods(name: String): List<ClassGraph.Method> = members(name)?.methods.orEmpty()

    private fun members(name: String): DexMembers? {
        memberCache.get(name)?.let { return it }
        val location = classDataOffsets[name] ?: return null
        val parsed = try {
            parseClassData(sources[location.first], location.second)
        } catch (_: DexFormatException) {
            DexMembers(emptyList(), emptyList(), emptyList())
        }
        memberCache.put(name, parsed)
        return parsed
    }

    override fun hierarchy(name: String): List<ClassGraph.Header> {
        val result = ArrayList<ClassGraph.Header>(8)
        val seen = HashSet<String>()
        var current = classIndex[name]
        while (current != null && seen.add(current.name)) {
            result += current
            current = current.superName?.let(classIndex::get)
        }
        return result
    }

    override fun isSubclassOf(name: String, superDotted: String): Boolean =
        hierarchy(name).any { it.name == superDotted }

    override fun implementsInterface(name: String, interfaceDotted: String): Boolean {
        val seen = HashSet<String>()
        fun visit(type: String): Boolean {
            if (type == interfaceDotted) return true
            if (!seen.add(type)) return false
            val header = classIndex[type] ?: return false
            if (declaredInterfaces[type].orEmpty().any { it == interfaceDotted }) return true
            if (header.superName?.let(::visit) == true) return true
            return declaredInterfaces[type].orEmpty().any(::visit)
        }
        return visit(name)
    }

    override fun declaresInterface(name: String, interfaceDotted: String): Boolean =
        declaredInterfaces[name].orEmpty().contains(interfaceDotted)

    override fun staticFieldConstants(name: String): Map<String, String> {
        val members = members(name) ?: return emptyMap()
        val staticNames = members.fields.filter { ClassGraph.isStatic(it.flags) }.mapTo(HashSet()) { it.name }
        if (staticNames.isEmpty()) return emptyMap()
        val methodIndex = members.methods.indexOfFirst { it.name == "<clinit>" }
        if (methodIndex < 0) return emptyMap()
        val codeOff = members.codeOffsets.getOrNull(methodIndex) ?: return emptyMap()
        if (codeOff == 0) return emptyMap()
        val location = classDataOffsets[name] ?: return emptyMap()
        val elements = parseElements(sources[location.first], codeOff) ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        var lastString: String? = null
        var lastIndex = 0
        elements.forEachIndexed { index, element ->
            when (element) {
                is BodyElement.Constant -> {
                    lastString = element.value
                    lastIndex = index
                }
                is BodyElement.FieldRef -> {
                    if (element.owner == name && element.write && element.name in staticNames &&
                        lastString != null && index - lastIndex <= CONSTANT_WINDOW
                    ) {
                        result[element.name] = lastString!!
                    }
                }
                else -> Unit
            }
        }
        return result
    }

    override fun methodEvidence(className: String, methodName: String, params: List<String>): ClassGraph.MethodEvidence? {
        val members = members(className) ?: return null
        val methodIndex = members.methods.indexOfFirst { it.name == methodName && it.params == params }
        if (methodIndex < 0) return null
        val method = members.methods[methodIndex]
        if (ClassGraph.isAbstract(method.flags)) return null
        val codeOff = members.codeOffsets.getOrNull(methodIndex) ?: return null
        if (codeOff == 0) return null
        val location = classDataOffsets[className] ?: return null
        val source = sources[location.first]
        val elements = parseElements(source, codeOff) ?: return null
        val fields = ArrayList<ClassGraph.FieldEvidence>()
        val calls = ArrayList<ClassGraph.CallEvidence>()
        val strings = ArrayList<String>()
        for (element in elements) {
            when (element) {
                is BodyElement.Constant -> strings += element.value
                is BodyElement.FieldRef -> fields += ClassGraph.FieldEvidence(
                    owner = element.owner, name = element.name, type = element.type, write = element.write,
                )
                is BodyElement.Call -> calls += ClassGraph.CallEvidence(owner = element.owner, name = element.name)
            }
        }
        return ClassGraph.MethodEvidence(fields = fields, calls = calls, strings = strings)
    }

    private sealed interface BodyElement {
        class Constant(val value: String) : BodyElement
        class FieldRef(val owner: String, val name: String, val type: String, val write: Boolean) : BodyElement
        class Call(val owner: String, val name: String) : BodyElement
    }

    /**
     * Bounded linear sweep of one method body. Every access is bounds-checked against the source
     * end; an unknown opcode, a table index out of range, or an oversized body yields null instead
     * of a partially decoded stream. Switch/array payload pseudo-instructions are skipped by size.
     */
    private fun parseElements(source: DexSource, codeOff: Int): List<BodyElement>? {
        val data = source.bytes
        val end = source.end
        if (codeOff <= 0 || codeOff + 16 > end) return null
        val unitCount = readInt(data, codeOff + 12, end) ?: return null
        if (unitCount <= 0 || unitCount > MAX_BODY_UNITS) return null
        val base = codeOff + 16
        if (base.toLong() + unitCount * 2L > end) return null
        val elements = ArrayList<BodyElement>()
        var cursor = 0
        while (cursor < unitCount) {
            if (elements.size >= MAX_BODY_ELEMENTS) return null
            val offset = base + cursor * 2
            val unit = readShort(data, offset, end) ?: return null
            if (unit == 0x0100) { // packed-switch payload
                val size = readShort(data, offset + 2, end) ?: return null
                cursor += 4 + size * 2
                continue
            }
            if (unit == 0x0200) { // sparse-switch payload
                val size = readShort(data, offset + 2, end) ?: return null
                cursor += 2 + size * 4
                continue
            }
            if (unit == 0x0300) { // fill-array-data payload
                val width = readShort(data, offset + 2, end) ?: return null
                val size = readInt(data, offset + 4, end) ?: return null
                if (width == 0 || size < 0 || size > MAX_BODY_UNITS) return null
                val units = (size.toLong() * width + 1) / 2
                if (units > MAX_BODY_UNITS) return null
                cursor += 4 + units.toInt()
                continue
            }
            val op = unit and 0xff
            val width = WIDTH[op]
            if (width == 0 || cursor + width > unitCount) return null
            when {
                op == 0x1a -> {
                    val index = readShort(data, offset + 2, end) ?: return null
                    val value = source.strings.getOrNull(index) ?: return null
                    elements += BodyElement.Constant(value)
                }
                op == 0x1b -> {
                    val index = readInt(data, offset + 2, end) ?: return null
                    val value = source.strings.getOrNull(index) ?: return null
                    elements += BodyElement.Constant(value)
                }
                FIELD_READ[op] || FIELD_WRITE[op] -> {
                    val index = readShort(data, offset + 2, end) ?: return null
                    val id = source.fields.getOrNull(index) ?: return null
                    elements += BodyElement.FieldRef(id.owner, id.name, id.type, FIELD_WRITE[op])
                }
                INVOKE[op] -> {
                    val index = readShort(data, offset + 2, end) ?: return null
                    val id = source.methods.getOrNull(index) ?: return null
                    elements += BodyElement.Call(id.owner, id.name)
                }
            }
            cursor += width
        }
        if (cursor != unitCount) return null
        return elements
    }

    private class DexFormatException(message: String) : Exception(message)

    private fun parseClassData(source: DexSource, offset: Int): DexMembers {
        if (offset <= 0 || offset >= source.end) throw DexFormatException("class_data offset out of bounds")
        var cursor = offset
        var parsed = readUleb(source, cursor)
        val staticFields = parsed.first
        cursor = parsed.second
        parsed = readUleb(source, cursor)
        val instanceFields = parsed.first
        cursor = parsed.second
        parsed = readUleb(source, cursor)
        val directMethods = parsed.first
        cursor = parsed.second
        parsed = readUleb(source, cursor)
        val virtualMethods = parsed.first
        cursor = parsed.second
        val fieldCount = staticFields + instanceFields
        val methodCount = directMethods + virtualMethods
        if (fieldCount !in 0..MAX_MEMBERS_PER_CLASS || methodCount !in 0..MAX_MEMBERS_PER_CLASS) {
            throw DexFormatException("class_data member count exceeds limit")
        }
        val fields = ArrayList<ClassGraph.Field>(fieldCount)
        // field_idx_diff and method_idx_diff are differences within their own list: the static and
        // instance lists, and the direct and virtual lists, each restart indexing at 0.
        for (count in listOf(staticFields, instanceFields)) {
            var fieldIndex = 0
            repeat(count) {
                parsed = readUleb(source, cursor)
                val diff = parsed.first
                cursor = parsed.second
                parsed = readUleb(source, cursor)
                val flags = parsed.first
                cursor = parsed.second
                fieldIndex += diff
                val id = source.fields.getOrNull(fieldIndex) ?: throw DexFormatException("field id out of bounds")
                fields += ClassGraph.Field(id.name, id.type, flags)
            }
        }
        val methods = ArrayList<ClassGraph.Method>(methodCount)
        val codeOffsets = ArrayList<Int>(methodCount)
        for (count in listOf(directMethods, virtualMethods)) {
            var methodIndex = 0
            repeat(count) {
                parsed = readUleb(source, cursor)
                val diff = parsed.first
                cursor = parsed.second
                parsed = readUleb(source, cursor)
                val flags = parsed.first
                cursor = parsed.second
                parsed = readUleb(source, cursor)
                val codeOff = parsed.first
                cursor = parsed.second
                methodIndex += diff
                val id = source.methods.getOrNull(methodIndex) ?: throw DexFormatException("method id out of bounds")
                methods += ClassGraph.Method(id.name, id.proto.params, id.proto.ret, flags)
                codeOffsets += codeOff
            }
        }
        return DexMembers(fields, methods, codeOffsets)
    }

    private fun readUleb(source: DexSource, start: Int): Pair<Int, Int> {
        var cursor = start
        var value = 0
        var shift = 0
        repeat(5) {
            if (cursor >= source.end) throw DexFormatException("uleb128 past end")
            val byte = source.bytes[cursor].toInt() and 0xff
            cursor++
            value = value or ((byte and 0x7f) shl shift)
            if (byte and 0x80 == 0) return value to cursor
            shift += 7
        }
        throw DexFormatException("uleb128 too long")
    }

    companion object {
        private const val MAX_MEMBERS_PER_CLASS = 32_768
        private const val MAX_BODY_UNITS = 65_536
        private const val MAX_BODY_ELEMENTS = 8_192
        private const val CONSTANT_WINDOW = 32

        /** Dalvik instruction widths in code units; 0 marks an unused opcode (body refused). */
        private val WIDTH = IntArray(256).also { width ->
            for (op in 0x00..0x01) width[op] = 1
            width[0x02] = 2; width[0x03] = 3
            width[0x04] = 1; width[0x05] = 2; width[0x06] = 3
            width[0x07] = 1; width[0x08] = 2; width[0x09] = 3
            for (op in 0x0a..0x11) width[op] = 1
            width[0x12] = 1; width[0x13] = 2; width[0x14] = 3; width[0x15] = 2
            width[0x16] = 2; width[0x17] = 3; width[0x18] = 5; width[0x19] = 2
            width[0x1a] = 2; width[0x1b] = 3; width[0x1c] = 2
            width[0x1d] = 1; width[0x1e] = 1; width[0x1f] = 2
            width[0x20] = 2; width[0x21] = 1; width[0x22] = 2; width[0x23] = 2
            width[0x24] = 3; width[0x25] = 3; width[0x26] = 3
            width[0x27] = 1; width[0x28] = 1; width[0x29] = 2; width[0x2a] = 3
            width[0x2b] = 3; width[0x2c] = 3
            for (op in 0x2d..0x31) width[op] = 2
            for (op in 0x32..0x3d) width[op] = 2
            // 0x3e-0x43 unused; bodies containing them are refused.
            for (op in 0x44..0x6d) width[op] = 2
            for (op in 0x6e..0x72) width[op] = 3
            // 0x73 unused.
            for (op in 0x74..0x78) width[op] = 3
            // 0x79-0x7a unused.
            for (op in 0x7b..0x8f) width[op] = 1
            for (op in 0x90..0xaf) width[op] = 2
            for (op in 0xb0..0xcf) width[op] = 1
            for (op in 0xd0..0xe2) width[op] = 2
            // 0xe3-0xf9 unused.
            width[0xfa] = 4; width[0xfb] = 4; width[0xfc] = 3; width[0xfd] = 3
            width[0xfe] = 2; width[0xff] = 2
        }

        // iget* = 0x52-0x58, iput* = 0x59-0x5f, sget* = 0x60-0x66, sput* = 0x67-0x6d.
        private val FIELD_READ = BooleanArray(256).also { for (op in 0x52..0x58) it[op] = true; for (op in 0x60..0x66) it[op] = true }
        private val FIELD_WRITE = BooleanArray(256).also { for (op in 0x59..0x5f) it[op] = true; for (op in 0x67..0x6d) it[op] = true }
        private val INVOKE = BooleanArray(256).also { for (op in 0x6e..0x72) it[op] = true; for (op in 0x74..0x78) it[op] = true }
        private const val MAX_DEX_ENTRIES = 64
        private const val MAX_DEX_BYTES = 128L * 1024 * 1024
        private const val MAX_TOTAL_DEX_BYTES = 256L * 1024 * 1024
        private const val MAX_CLASS_DEFS = 400_000
        private const val MAX_STRING_IDS = 4_000_000
        private const val MAX_TYPE_IDS = 1_000_000
        private const val MAX_ZIP_ENTRIES = 100_000

        internal val DEX_ENTRY = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")

        /** Parses the `classes*.dex` payloads of the given APK files. Returns null on hard limits. */
        fun load(files: List<File>): DexClassGraph? {
            if (files.isEmpty() || files.size > MAX_DEX_ENTRIES) return null
            val sources = ArrayList<DexSource>()
            val classIndex = LinkedHashMap<String, ClassGraph.Header>()
            val interfaces = LinkedHashMap<String, List<String>>()
            val classData = LinkedHashMap<String, Pair<Int, Int>>()
            val warnings = ArrayList<String>()
            var total = 0L
            for (file in files) {
                if (!file.isFile || !file.canRead()) return null
                ZipFile(file).use { zip ->
                    val allEntries = zip.entries().asSequence().toList()
                    if (allEntries.size > MAX_ZIP_ENTRIES) return null
                    val dexEntries = allEntries
                        .filter { !it.isDirectory && DEX_ENTRY.matches(it.name) }
                        .sortedBy { it.name }
                    for (entry in dexEntries) {
                        if (entry.size <= 0L || entry.size > MAX_DEX_BYTES) {
                            warnings += "dex size limit"
                            continue
                        }
                        if (entry.size > MAX_TOTAL_DEX_BYTES - total) return null
                        val bytes = zip.getInputStream(entry).use { it.readNBytes(entry.size.toInt()) }
                        if (bytes.size != entry.size.toInt()) return null
                        total += bytes.size
                        val sourceIndex = sources.size
                        parseSource(bytes, classIndex, interfaces, classData, warnings, sourceIndex)
                            ?.let { sources += it }
                    }
                }
            }
            if (sources.isEmpty()) return null
            return DexClassGraph(sources, classIndex, interfaces, classData, BoundedMemberCache(), warnings)
        }

        private fun parseSource(
            data: ByteArray,
            classIndex: MutableMap<String, ClassGraph.Header>,
            interfaces: MutableMap<String, List<String>>,
            classData: MutableMap<String, Pair<Int, Int>>,
            warnings: MutableList<String>,
            sourceIndex: Int,
        ): DexSource? {
            if (data.size < 0x70 || data[0] != 'd'.code.toByte() || data[1] != 'e'.code.toByte() ||
                data[2] != 'x'.code.toByte() || data[3] != '\n'.code.toByte() || data[7] != 0.toByte()
            ) {
                warnings += "bad dex magic"
                return null
            }
            val header = Header.read(data) ?: run {
                warnings += "bad dex header"
                return null
            }
            val end = data.size
            val strings = ArrayList<String?>(header.stringIdsSize)
            for (index in 0 until header.stringIdsSize) {
                val offset = readInt(data, header.stringIdsOff + index * 4, end) ?: return null
                strings += readDexString(data, offset, end)
            }
            val types = ArrayList<String?>(header.typeIdsSize)
            for (index in 0 until header.typeIdsSize) {
                val stringIndex = readInt(data, header.typeIdsOff + index * 4, end) ?: return null
                types += strings.getOrNull(stringIndex)
            }
            val protos = ArrayList<Proto>(header.protoIdsSize)
            for (index in 0 until header.protoIdsSize) {
                val base = header.protoIdsOff + index * 12
                val returnIndex = readInt(data, base + 4, end) ?: return null
                val parametersOff = readInt(data, base + 8, end) ?: return null
                val ret = types.getOrNull(returnIndex) ?: "V"
                val params = readTypeList(data, parametersOff, end, types) ?: return null
                protos += Proto(ret, params)
            }
            val fieldIds = ArrayList<FieldId>(header.fieldIdsSize)
            for (index in 0 until header.fieldIdsSize) {
                val base = header.fieldIdsOff + index * 8
                // field_id_item: class_idx u16, type_idx u16, name_idx u32.
                val classIndex = readShort(data, base, end) ?: return null
                val typeIndex = readShort(data, base + 2, end) ?: return null
                val nameIndex = readInt(data, base + 4, end) ?: return null
                fieldIds += FieldId(
                    owner = types.getOrNull(classIndex)?.let(ClassGraph::dotted) ?: "",
                    type = types.getOrNull(typeIndex) ?: "I",
                    name = strings.getOrNull(nameIndex) ?: "",
                )
            }
            val methodIds = ArrayList<MethodId>(header.methodIdsSize)
            for (index in 0 until header.methodIdsSize) {
                val base = header.methodIdsOff + index * 8
                // method_id_item: class_idx u16, proto_idx u16, name_idx u32.
                val classIndex = readShort(data, base, end) ?: return null
                val protoIndex = readShort(data, base + 2, end) ?: return null
                val nameIndex = readInt(data, base + 4, end) ?: return null
                methodIds += MethodId(
                    owner = types.getOrNull(classIndex)?.let(ClassGraph::dotted) ?: "",
                    proto = protos.getOrNull(protoIndex) ?: Proto("V", emptyList()),
                    name = strings.getOrNull(nameIndex) ?: "",
                )
            }
            if (header.classDefsSize > MAX_CLASS_DEFS) {
                warnings += "class defs exceed limit"
                return null
            }
            for (index in 0 until header.classDefsSize) {
                val base = header.classDefsOff + index * 32
                val typeIndex = readInt(data, base, end) ?: return null
                val flags = readInt(data, base + 4, end) ?: return null
                val superIndex = readInt(data, base + 8, end) ?: return null
                val interfacesOff = readInt(data, base + 12, end) ?: return null
                val classDataOff = readInt(data, base + 24, end) ?: return null
                val name = types.getOrNull(typeIndex)?.let(ClassGraph::dotted) ?: continue
                val superName = if (superIndex == -1) null else types.getOrNull(superIndex)?.let(ClassGraph::dotted)
                val declared = readTypeList(data, interfacesOff, end, types)
                    ?.map(ClassGraph::dotted).orEmpty()
                if (!classIndex.containsKey(name)) {
                    classIndex[name] = ClassGraph.Header(name, flags, superName, declared)
                    interfaces[name] = declared
                } else if (classData[name]?.second == 0 && classDataOff != 0) {
                    // A class may be split across DEX files; prefer the definition with class data.
                    classIndex[name] = ClassGraph.Header(name, flags, superName, declared)
                    interfaces[name] = declared
                }
                if (classDataOff != 0) classData[name] = sourceIndex to classDataOff
            }
            return DexSource(data, end, strings, fieldIds, methodIds)
        }

        private fun readTypeList(
            data: ByteArray,
            offset: Int,
            end: Int,
            types: List<String?>,
        ): List<String>? {
            if (offset == 0) return emptyList()
            val size = readInt(data, offset, end) ?: return null
            if (size < 0 || size > 65_535 || offset + 4L + size * 2L > end) return null
            val result = ArrayList<String>(size)
            for (index in 0 until size) {
                val typeIndex = readShort(data, offset + 4 + index * 2, end) ?: return null
                result += types.getOrNull(typeIndex) ?: "I"
            }
            return result
        }

        private fun readDexString(data: ByteArray, offset: Int, end: Int): String? {
            if (offset <= 0 || offset >= end) return null
            var cursor = offset
            // Skip the uleb128 UTF-16 length; the payload is terminated by a NUL byte.
            var shift = 0
            while (true) {
                if (cursor >= end) return null
                val byte = data[cursor].toInt() and 0xff
                cursor++
                if (byte and 0x80 == 0) break
                shift += 7
                if (shift > 28) return null
            }
            val start = cursor
            while (cursor < end && data[cursor].toInt() != 0) cursor++
            if (cursor >= end || cursor - start > 65_536) return null
            return String(data, start, cursor - start, Charsets.UTF_8)
        }

        private fun readInt(data: ByteArray, offset: Int, end: Int): Int? {
            if (offset < 0 || offset + 4 > end) return null
            return (data[offset].toInt() and 0xff) or
                ((data[offset + 1].toInt() and 0xff) shl 8) or
                ((data[offset + 2].toInt() and 0xff) shl 16) or
                ((data[offset + 3].toInt() and 0xff) shl 24)
        }

        private fun readShort(data: ByteArray, offset: Int, end: Int): Int? {
            if (offset < 0 || offset + 2 > end) return null
            return (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)
        }

        private class Header(
            val stringIdsSize: Int, val stringIdsOff: Int,
            val typeIdsSize: Int, val typeIdsOff: Int,
            val protoIdsSize: Int, val protoIdsOff: Int,
            val fieldIdsSize: Int, val fieldIdsOff: Int,
            val methodIdsSize: Int, val methodIdsOff: Int,
            val classDefsSize: Int, val classDefsOff: Int,
        ) {
            companion object {
                fun read(data: ByteArray): Header? {
                    if (data.size < 0x70) return null
                    fun u32(offset: Int): Int =
                        (data[offset].toInt() and 0xff) or
                            ((data[offset + 1].toInt() and 0xff) shl 8) or
                            ((data[offset + 2].toInt() and 0xff) shl 16) or
                            ((data[offset + 3].toInt() and 0xff) shl 24)

                    val headerSize = u32(36)
                    val endian = u32(40)
                    if (headerSize < 0x70 || endian != 0x12345678) return null
                    val header = Header(
                        u32(56), u32(60), u32(64), u32(68), u32(72), u32(76),
                        u32(80), u32(84), u32(88), u32(92), u32(96), u32(100),
                    )
                    fun fits(count: Int, offset: Int, itemSize: Int): Boolean =
                        count >= 0 && offset >= 0 && count.toLong() * itemSize + offset <= data.size
                    if (!fits(header.stringIdsSize, header.stringIdsOff, 4) ||
                        !fits(header.typeIdsSize, header.typeIdsOff, 4) ||
                        !fits(header.protoIdsSize, header.protoIdsOff, 12) ||
                        !fits(header.fieldIdsSize, header.fieldIdsOff, 8) ||
                        !fits(header.methodIdsSize, header.methodIdsOff, 8) ||
                        !fits(header.classDefsSize, header.classDefsOff, 32)
                    ) return null
                    if (header.stringIdsSize > MAX_STRING_IDS || header.typeIdsSize > MAX_TYPE_IDS) return null
                    return header
                }
            }
        }
    }
}
