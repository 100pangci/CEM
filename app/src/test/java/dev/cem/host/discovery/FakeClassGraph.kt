package dev.cem.host.discovery

/** Minimal in-memory [ClassGraph] for resolver unit tests. */
internal class FakeClassGraph : ClassGraph {
    private val headers = LinkedHashMap<String, ClassGraph.Header>()
    private val fields = LinkedHashMap<String, MutableList<ClassGraph.Field>>()
    private val methods = LinkedHashMap<String, MutableList<ClassGraph.Method>>()
    private val constants = LinkedHashMap<String, MutableMap<String, String>>()
    private val evidence = LinkedHashMap<String, ClassGraph.MethodEvidence>()

    fun addClass(
        name: String,
        flags: Int = ClassGraph.ACC_PUBLIC,
        superName: String? = "java.lang.Object",
        interfaces: List<String> = emptyList(),
    ): FakeClassGraph {
        headers[name] = ClassGraph.Header(name, flags, superName, interfaces)
        fields[name] = mutableListOf()
        methods[name] = mutableListOf()
        return this
    }

    fun addField(
        className: String,
        name: String,
        type: String,
        flags: Int = ClassGraph.ACC_PUBLIC,
    ): FakeClassGraph {
        fields.getOrPut(className) { mutableListOf() } += ClassGraph.Field(name, type, flags)
        return this
    }

    fun addMethod(
        className: String,
        name: String,
        params: List<String> = emptyList(),
        ret: String = "V",
        flags: Int = ClassGraph.ACC_PUBLIC,
    ): FakeClassGraph {
        methods.getOrPut(className) { mutableListOf() } += ClassGraph.Method(name, params, ret, flags)
        return this
    }

    override fun header(name: String): ClassGraph.Header? = headers[name]

    override fun headers(): Collection<ClassGraph.Header> = headers.values

    override fun fields(name: String): List<ClassGraph.Field> = fields[name].orEmpty()

    override fun methods(name: String): List<ClassGraph.Method> = methods[name].orEmpty()

    override fun hierarchy(name: String): List<ClassGraph.Header> {
        val result = ArrayList<ClassGraph.Header>()
        val seen = HashSet<String>()
        var current = headers[name]
        while (current != null && seen.add(current.name)) {
            result += current
            current = current.superName?.let(headers::get)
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
            val header = headers[type] ?: return false
            if (header.interfaces.contains(interfaceDotted)) return true
            if (header.superName?.let(::visit) == true) return true
            return header.interfaces.any(::visit)
        }
        return visit(name)
    }

    override fun declaresInterface(name: String, interfaceDotted: String): Boolean =
        headers[name]?.interfaces?.contains(interfaceDotted) == true

    fun addStaticConstants(className: String, values: Map<String, String>): FakeClassGraph {
        constants.getOrPut(className) { LinkedHashMap() }.putAll(values)
        return this
    }

    fun clearStaticConstants(className: String): FakeClassGraph {
        constants.remove(className)
        return this
    }

    fun addMethodEvidence(
        className: String,
        methodName: String,
        fields: List<ClassGraph.FieldEvidence> = emptyList(),
        calls: List<ClassGraph.CallEvidence> = emptyList(),
        strings: List<String> = emptyList(),
    ): FakeClassGraph {
        evidence["$className.$methodName"] =
            ClassGraph.MethodEvidence(fields = fields, calls = calls, strings = strings)
        return this
    }

    override fun staticFieldConstants(name: String): Map<String, String> = constants[name].orEmpty()

    override fun methodEvidence(
        className: String,
        methodName: String,
        params: List<String>,
    ): ClassGraph.MethodEvidence? = evidence["$className.$methodName"]
}
