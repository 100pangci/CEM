package dev.cem.probe

internal object ProbeScope {
    const val STABLE = "com.android.chrome"

    fun acceptsProcess(systemServer: Boolean, processName: String): Boolean =
        !systemServer && processName == STABLE

    fun acceptsPackage(stableBrowser: Boolean, packageName: String, firstPackage: Boolean): Boolean =
        stableBrowser && firstPackage && packageName == STABLE
}
