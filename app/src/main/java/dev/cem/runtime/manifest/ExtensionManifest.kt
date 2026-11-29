package dev.cem.runtime.manifest

/** Injection timing accepted by the Phase 1 runtime. */
enum class RunAt(val wireName: String) {
    DOCUMENT_START("document_start"),
    DOCUMENT_END("document_end"),
    DOCUMENT_IDLE("document_idle");

    companion object {
        fun fromWireName(value: String): RunAt? = values().firstOrNull { it.wireName == value }
    }
}

/**
 * Only the isolated world is supported. `MAIN` would let a content script share
 * page globals, so it is rejected rather than silently downgraded.
 */
enum class World(val wireName: String) {
    ISOLATED("ISOLATED");

    companion object {
        fun fromWireName(value: String): World? = values().firstOrNull { it.wireName == value }
    }
}

/** Validated Chrome extension version (1-4 dot-separated 0..65535 components). */
data class ExtensionVersion(val text: String) {
    override fun toString(): String = text
}

data class ContentScript(
    val matches: List<MatchPattern>,
    val excludeMatches: List<MatchPattern>,
    val js: List<String>,
    val runAt: RunAt,
    val world: World,
    val allFrames: Boolean,
) {
    /** Include patterns are ORed; any exclude pattern wins. */
    fun matchesUrl(url: String): Boolean =
        matches.any { it.matches(url) } && excludeMatches.none { it.matches(url) }
}

/** The minimal, validated manifest understood by the Phase 1 runtime. */
data class ExtensionManifest(
    val manifestVersion: Int,
    val name: String,
    val version: ExtensionVersion,
    val contentScripts: List<ContentScript>,
    val permissions: Set<String> = emptySet(),
    /** Optional public key for local ID derivation; never proof of a signed package. */
    val key: String? = null,
    /** Local PNGs for CEM display only; not an extension resource origin. */
    val icons: Map<Int, String> = emptyMap(),
)
