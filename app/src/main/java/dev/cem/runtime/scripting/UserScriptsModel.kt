package dev.cem.runtime.scripting

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstalledExtension

/** Chrome's `userScripts.ExecutionWorld` values supported by this registry. */
internal object UserScriptWorlds {
    const val MAIN = "MAIN"
    const val USER_SCRIPT = "USER_SCRIPT"
    val ALL = setOf(MAIN, USER_SCRIPT)
}

internal object UserScriptRunAt {
    const val DOCUMENT_START = "document_start"
    const val DOCUMENT_END = "document_end"
    const val DOCUMENT_IDLE = "document_idle"
    val ALL = setOf(DOCUMENT_START, DOCUMENT_END, DOCUMENT_IDLE)
}

/** One `userScripts.ScriptSource`: exactly one of inline [code] or extension-relative [file]. */
internal data class UserScriptSource(
    val code: String? = null,
    val file: String? = null,
) {
    init {
        require((code == null) != (file == null)) { "exactly one of code or file is required" }
    }
}

/** Validated `userScripts.RegisteredUserScript` value stored by the registry. */
internal data class RegisteredUserScript(
    val id: String,
    val matches: List<String>,
    val excludeMatches: List<String>,
    val includeGlobs: List<String>,
    val excludeGlobs: List<String>,
    val js: List<UserScriptSource>,
    val runAt: String,
    val world: String,
    val worldId: String?,
    val allFrames: Boolean,
)

internal data class UserScriptWorldConfiguration(
    val worldId: String,
    val csp: String?,
    val messaging: Boolean?,
)

/**
 * Live authorization facts for one extension's `userScripts` API.
 *
 * Only the platform's install owner and Permission Manager may construct this. [apiPermissions]
 * contains granted permissions, never bare manifest requests. The registry consults the provider
 * before every operation, so revoking `userScripts`, disabling the extension or rotating its
 * installation generation takes effect immediately.
 */
internal data class UserScriptsAccess(
    val installation: InstallationRef,
    val enabled: Boolean,
    val apiPermissions: Set<String>,
    val hostPermissions: List<dev.cem.runtime.manifest.MatchPattern> = emptyList(),
) {
    val hasPermission: Boolean get() = enabled && "userScripts" in apiPermissions
}

/** Strict view over an installation revision; grants must already have been persisted. */
internal fun InstalledExtension.userScriptsAccess(
    grantedHostPermissions: List<dev.cem.runtime.manifest.MatchPattern> = emptyList(),
): UserScriptsAccess {
    val declaredApi: Set<String> = compatibility?.permissions?.toSet() ?: manifest.permissions
    return UserScriptsAccess(
        installation = InstallationRef(identity, generation),
        enabled = enabled,
        apiPermissions = declaredApi.filterTo(linkedSetOf()) { it in grantedPermissions },
        hostPermissions = grantedHostPermissions.toList(),
    )
}

/**
 * Bounds for persisted user scripts. Script sources are stored as submitted, so the byte bound
 * applies to the complete per-extension document as well as to each source string.
 */
internal data class UserScriptsLimits(
    val maxScriptsPerExtension: Int = 1_000,
    val maxMatchesPerScript: Int = 128,
    val maxGlobsPerScript: Int = 128,
    val maxPatternChars: Int = 2_048,
    val maxGlobChars: Int = 2_048,
    val maxSourcesPerScript: Int = 32,
    val maxSourceChars: Int = 1_048_576,
    val maxScriptChars: Int = 2_097_152,
    val maxIdChars: Int = 128,
    val maxWorldIdChars: Int = 64,
    val maxCspChars: Int = 4_096,
    val maxWorldConfigurations: Int = 16,
    val maxStateBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maxScriptsPerExtension > 0)
        require(maxMatchesPerScript >= 0)
        require(maxGlobsPerScript >= 0)
        require(maxPatternChars > 0)
        require(maxGlobChars > 0)
        require(maxSourcesPerScript > 0)
        require(maxSourceChars > 0)
        require(maxScriptChars > 0)
        require(maxIdChars > 0)
        require(maxWorldIdChars > 0)
        require(maxCspChars >= 0)
        require(maxWorldConfigurations >= 0)
        require(maxStateBytes > 0L)
    }

    companion object {
        val DEFAULT = UserScriptsLimits()
    }
}

internal enum class UserScriptsError {
    UNAUTHORIZED,
    PERMISSION_DENIED,
    STALE_INSTALLATION,
    INVALID_ARGUMENT,
    DUPLICATE_ID,
    NOT_FOUND,
    LIMIT_EXCEEDED,
    STORAGE_ERROR,
    CORRUPT_STATE,
}

internal sealed class UserScriptsResult<out T> {
    data class Success<T>(val value: T) : UserScriptsResult<T>()

    data class Failure(
        val error: UserScriptsError,
        val message: String,
        val path: String? = null,
    ) : UserScriptsResult<Nothing>()
}

/**
 * Chrome-style `*`/`?` URL glob used by `includeGlobs` and `excludeGlobs`.
 *
 * Matching is iterative and bounded by the two input lengths, so a hostile glob cannot trigger
 * exponential backtracking. Globs never grant host access; they only select among URLs the
 * execution backend has already authorized.
 */
internal class UserScriptGlob private constructor(
    val source: String,
) {
    fun matches(url: String): Boolean {
        var globIndex = 0
        var urlIndex = 0
        var star = -1
        var starUrl = 0
        while (urlIndex < url.length) {
            when {
                globIndex < source.length && source[globIndex] == '*' -> {
                    star = globIndex++
                    starUrl = urlIndex
                }
                globIndex < source.length &&
                    (source[globIndex] == '?' || source[globIndex] == url[urlIndex]) -> {
                    globIndex += 1
                    urlIndex += 1
                }
                star >= 0 -> {
                    globIndex = star + 1
                    urlIndex = ++starUrl
                }
                else -> return false
            }
        }
        while (globIndex < source.length && source[globIndex] == '*') globIndex += 1
        return globIndex == source.length
    }

    companion object {
        fun parse(source: String, limits: UserScriptsLimits = UserScriptsLimits.DEFAULT): UserScriptGlob? {
            if (source.isEmpty() || source.length > limits.maxGlobChars) return null
            if (source.any { it.isISOControl() }) return null
            return UserScriptGlob(source)
        }
    }
}
