package dev.cem.host.discovery

/**
 * Read-only class structure used by structural hook discovery.
 *
 * The production implementation is [DexClassGraph], which parses DEX payloads from the installed
 * APK set without loading host classes. Tests supply synthetic implementations so the resolver
 * rules can be exercised without an APK. Nothing here executes code.
 */
internal interface ClassGraph {
    data class Header(
        val name: String,
        val flags: Int,
        val superName: String?,
        val interfaces: List<String>,
    )

    data class Field(val name: String, val type: String, val flags: Int)

    data class Method(val name: String, val params: List<String>, val ret: String, val flags: Int)

    fun header(name: String): Header?

    fun headers(): Collection<Header>

    fun fields(name: String): List<Field>

    fun methods(name: String): List<Method>

    /** Declared superclass chain starting at [name] (inclusive), cycle-safe. */
    fun hierarchy(name: String): List<Header>

    fun isSubclassOf(name: String, superDotted: String): Boolean

    /** True when the class or one of its ancestors declares [interfaceDotted]. */
    fun implementsInterface(name: String, interfaceDotted: String): Boolean

    /** Declared interface edge only (the class's own `implements` list). */
    fun declaresInterface(name: String, interfaceDotted: String): Boolean

    /** One field access inside a method body; [owner] is a dotted class name. */
    data class FieldEvidence(val owner: String, val name: String, val type: String, val write: Boolean)

    /** One method invocation inside a method body; [owner] is a dotted class name. */
    data class CallEvidence(val owner: String, val name: String)

    /** Ordered body evidence for one method. Names only; never host object values. */
    data class MethodEvidence(
        val fields: List<FieldEvidence>,
        val calls: List<CallEvidence>,
        val strings: List<String>,
    )

    /**
     * Static initializer evidence: for each static field assigned inside `<clinit>`, the string
     * constant that flows into the assignment (nearest preceding `const-string` within a bounded
     * window). Empty when the graph has no bytecode view.
     */
    fun staticFieldConstants(name: String): Map<String, String> = emptyMap()

    /** Body evidence for the method named [methodName] with [params] on [className]. */
    fun methodEvidence(
        className: String,
        methodName: String,
        params: List<String> = emptyList(),
    ): MethodEvidence? = null

    companion object {
        // Access flags shared with DEX and java.lang.reflect.
        const val ACC_PUBLIC = 0x0001
        const val ACC_STATIC = 0x0008
        const val ACC_INTERFACE = 0x0200
        const val ACC_ABSTRACT = 0x0400
        const val ACC_SYNTHETIC = 0x1000

        fun isPublic(flags: Int) = flags and ACC_PUBLIC != 0
        fun isStatic(flags: Int) = flags and ACC_STATIC != 0
        fun isInterface(flags: Int) = flags and ACC_INTERFACE != 0
        fun isAbstract(flags: Int) = flags and ACC_ABSTRACT != 0
        fun isSynthetic(flags: Int) = flags and ACC_SYNTHETIC != 0

        /** Converts a DEX descriptor to a dotted class name; leaves primitives and arrays. */
        fun dotted(descriptor: String): String =
            if (descriptor.length >= 2 && descriptor[0] == 'L' && descriptor.last() == ';') {
                descriptor.substring(1, descriptor.length - 1).replace('/', '.')
            } else {
                descriptor
            }

        fun descriptor(dotted: String): String = when {
            dotted.length == 1 -> dotted // primitive
            dotted.startsWith("[") -> dotted
            else -> "L" + dotted.replace('.', '/') + ";"
        }
    }
}
