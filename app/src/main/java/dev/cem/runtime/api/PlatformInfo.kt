package dev.cem.runtime.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `runtime.PlatformInfo` with Chrome's enum spellings.
 *
 * Detection is intentionally host-independent and conservative: it inspects JVM system
 * properties only. A host that already knows the real browser platform should inject the values
 * instead of relying on the fallback.
 */
internal data class PlatformInfo(
    val os: String,
    val arch: String,
) {
    init {
        require(os in OPERATING_SYSTEMS) { "unsupported platform os: $os" }
        require(arch in ARCHITECTURES) { "unsupported platform arch: $arch" }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("os", os)
        put("arch", arch)
    }

    companion object {
        val OPERATING_SYSTEMS: Set<String> = linkedSetOf(
            "mac", "win", "android", "cros", "linux", "openbsd",
        )
        val ARCHITECTURES: Set<String> = linkedSetOf(
            "arm", "arm64", "x86-32", "x86-64", "mips", "mips64", "riscv64",
        )

        fun detect(): PlatformInfo = fromSystemProperties(
            osName = System.getProperty("os.name").orEmpty(),
            osArch = System.getProperty("os.arch").orEmpty(),
            vmName = System.getProperty("java.vm.name").orEmpty(),
        )

        internal fun fromSystemProperties(
            osName: String,
            osArch: String,
            vmName: String,
        ): PlatformInfo = PlatformInfo(
            os = operatingSystem(osName, vmName),
            arch = architecture(osArch),
        )

        private fun operatingSystem(osName: String, vmName: String): String {
            val os = osName.lowercase()
            val vm = vmName.lowercase()
            if ("android" in os || vm.startsWith("dalvik") || vm == "art" || vm.startsWith("art ")) {
                return "android"
            }
            return when {
                "windows" in os -> "win"
                "mac" in os || "darwin" in os -> "mac"
                "chromeos" in os || "cros" in os -> "cros"
                "openbsd" in os -> "openbsd"
                "linux" in os || "unix" in os -> "linux"
                // Chrome only ships these platforms; an unrecognised JVM host is not production
                // evidence, but runtime.getPlatformInfo still needs one of Chrome's enum values.
                else -> "linux"
            }
        }

        private fun architecture(osArch: String): String {
            val arch = osArch.lowercase()
            return when {
                arch in setOf("x86_64", "x86-64", "amd64", "x64") -> "x86-64"
                arch in setOf("x86", "i386", "i486", "i586", "i686", "x86-32") -> "x86-32"
                arch in setOf("aarch64", "arm64") -> "arm64"
                arch == "arm" || arch.startsWith("armv") -> "arm"
                arch in setOf("mips64", "mips64el") -> "mips64"
                arch in setOf("mips", "mipsel") -> "mips"
                arch == "riscv64" -> "riscv64"
                "64" in arch -> "x86-64"
                else -> "x86-32"
            }
        }
    }
}
