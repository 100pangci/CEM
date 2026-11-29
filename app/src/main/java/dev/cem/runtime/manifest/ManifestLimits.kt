package dev.cem.runtime.manifest

/**
 * Hard limits applied to untrusted manifest input. The defaults are deliberately
 * small: the Phase 1 runtime only accepts a tiny MV3 subset and never needs a
 * large manifest.
 */
data class ManifestLimits(
    val maxManifestChars: Int = 262_144,
    val maxJsonDepth: Int = 64,
    val maxContentScripts: Int = 32,
    val maxPatternsPerList: Int = 64,
    val maxJsFiles: Int = 32,
    val maxMatchPatternChars: Int = 2_048,
    val maxResourcePathChars: Int = 1_024,
    val maxNameChars: Int = 75,
    val maxVersionChars: Int = 64,
) {
    init {
        require(maxManifestChars > 0) { "maxManifestChars must be positive" }
        require(maxJsonDepth > 0) { "maxJsonDepth must be positive" }
        require(maxContentScripts >= 0) { "maxContentScripts must not be negative" }
        require(maxPatternsPerList >= 0) { "maxPatternsPerList must not be negative" }
        require(maxJsFiles >= 0) { "maxJsFiles must not be negative" }
        require(maxMatchPatternChars > 0) { "maxMatchPatternChars must be positive" }
        require(maxResourcePathChars > 0) { "maxResourcePathChars must be positive" }
        require(maxNameChars > 0) { "maxNameChars must be positive" }
        require(maxVersionChars > 0) { "maxVersionChars must be positive" }
    }

    companion object {
        val DEFAULT = ManifestLimits()
    }
}
