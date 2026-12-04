package dev.cem.network.dnr

import dev.cem.contract.InstallationRef
import dev.cem.runtime.install.InstalledExtension
import java.io.IOException
import kotlinx.serialization.json.JsonArray

/** Stable failure classes for the dispatchable declarativeNetRequest methods. */
internal enum class DnrServiceError {
    NOT_ACTIVATED,
    UNAUTHORIZED,
    STALE_INSTALLATION,
    PERMISSION_DENIED,
    INVALID_ARGUMENT,
    LIMIT_EXCEEDED,
    UNKNOWN_RULESET,
    STORE_REJECTED,
    STORAGE_ERROR,
    CORRUPT_STATE,
}

internal sealed class DnrServiceResult<out T> {
    data class Success<T>(val value: T) : DnrServiceResult<T>()

    data class Failure(
        val error: DnrServiceError,
        val message: String,
        val issues: List<DnrIssue> = emptyList(),
    ) : DnrServiceResult<Nothing>()
}

/** Snapshot of what one activation loaded, for diagnostics and dispatch replies. */
internal data class DnrActivationResult(
    val extensionId: String,
    val enabledRulesetIds: List<String>,
    val staticRuleCount: Int,
    val dynamicRuleCount: Int,
    val sessionRuleCount: Int,
    val droppedRulesetIds: List<String> = emptyList(),
)

/**
 * Owns all declarativeNetRequest rules for one browser profile.
 *
 * The service combines three sources:
 * - immutable static rulesets from [InstalledExtension] snapshots, parsed as a bounded stream;
 * - dynamic rules persisted per extension in [DnrPersistence];
 * - session rules that only live in this service instance.
 *
 * [access] is a live platform callback. It is consulted before every mutation, query and request
 * decision; returning null or an authority whose [InstallationRef] no longer matches the
 * activated revision stops that extension's rules immediately. A callback that throws is treated
 * as a denial. The service never derives permission from a URL, a rule field or the ruleset name.
 *
 * The class does not intercept network requests. [evaluate] is a pure decision API for a trusted
 * request backend that has already authenticated the request facts, and the backend must still
 * re-check web-accessible resources and apply the decision itself.
 */
internal class DnrExtensionService(
    private val persistence: DnrPersistence?,
    private val access: (String) -> DnrExtensionAuthority?,
    private val limits: DnrLimits = DnrLimits.DEFAULT,
    private val staticLimits: DnrStaticLimits = DnrStaticLimits.DEFAULT,
) {
    private val lock = Any()
    private val store = DnrRuleStore(limits)
    private val states = LinkedHashMap<String, ActiveRules>()
    private val engine = DeclarativeNetRequestEngine(store, limits) { extensionId ->
        try {
            val authority = access(extensionId) ?: return@DeclarativeNetRequestEngine false
            val state = synchronized(lock) { states[extensionId] } ?: return@DeclarativeNetRequestEngine false
            authority.hasPermission && authority.installation == state.installation
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Loads every rule source for [extension] and atomically replaces that extension's rules.
     *
     * Any malformed enabled static ruleset, corrupt persisted state, permission gap or stale
     * installation makes the whole activation fail closed: previously loaded rules for the
     * extension are removed rather than leaving a partially applied ruleset.
     */
    fun activate(
        extension: InstalledExtension,
        installOrder: Long = extension.generation,
    ): DnrServiceResult<DnrActivationResult> = synchronized(lock) {
        val extensionId = extension.id
        val authority = liveAuthority(extensionId)
            ?: return failClosed(extensionId, DnrServiceError.UNAUTHORIZED, "no live authorization for this extension")
        val expected = InstallationRef(extension.identity, extension.generation)
        if (authority.installation != expected) {
            return failClosed(
                extensionId,
                DnrServiceError.STALE_INSTALLATION,
                "authority is bound to a different installation generation",
            )
        }
        if (!extension.enabled || !authority.hasPermission) {
            return failClosed(extensionId, DnrServiceError.PERMISSION_DENIED, "declarativeNetRequest is not granted")
        }

        val declarations = when (val parsed = DnrStaticRulesets.parseDeclarations(extension.manifestJson, staticLimits)) {
            is DnrDeclarationResult.Rejected ->
                return failClosed(extensionId, DnrServiceError.INVALID_ARGUMENT, "static ruleset declaration rejected", parsed.issues)
            is DnrDeclarationResult.Accepted -> parsed.rulesets
        }

        val persisted = when (val loaded = persistence?.load(extensionId)) {
            null, DnrPersistedLoad.Absent -> DnrPersistedState()
            is DnrPersistedLoad.Corrupt ->
                return failClosed(extensionId, DnrServiceError.CORRUPT_STATE, loaded.reason)
            is DnrPersistedLoad.Loaded -> loaded.state
        }

        val declaredIds = declarations.mapTo(linkedSetOf()) { it.id }
        val defaultEnabled = declarations.filter { it.enabledByDefault }.mapTo(linkedSetOf()) { it.id }
        val requestedEnabled = persisted.enabledRulesetIds ?: defaultEnabled
        val dropped = (requestedEnabled.filterNot { it in declaredIds } +
            persisted.disabledStaticRules.keys.filterNot { it in declaredIds }).distinct().sorted()
        val enabled = declarations.filter { it.id in requestedEnabled }.mapTo(linkedSetOf()) { it.id }
        val disabled = persisted.disabledStaticRules
            .filterKeys { it in declaredIds }
            .mapValues { (_, ids) -> ids.toSet() }

        val previousSession = states[extensionId]
        val sessionRaw = previousSession?.sessionRaw ?: JsonArray(emptyList())
        val dynamicRules = when (val parsed = parseRawRules(persisted.dynamicRules, dynamicKey(extensionId))) {
            is DnrServiceResult.Failure ->
                return failClosed(extensionId, parsed.error, parsed.message, parsed.issues)
            is DnrServiceResult.Success -> parsed.value
        }
        val sessionRules = when (val parsed = parseRawRules(sessionRaw, sessionKey(extensionId))) {
            is DnrServiceResult.Failure ->
                return failClosed(extensionId, parsed.error, parsed.message, parsed.issues)
            is DnrServiceResult.Success -> parsed.value
        }
        if (dynamicRules.size + sessionRules.size > staticLimits.maxDynamicAndSessionRules) {
            return failClosed(
                extensionId,
                DnrServiceError.LIMIT_EXCEEDED,
                "dynamic and session rules total ${dynamicRules.size + sessionRules.size}; " +
                    "limit is ${staticLimits.maxDynamicAndSessionRules}",
            )
        }
        hostAccessIssue(dynamicRules, authority, "\$")?.let {
            return failClosed(extensionId, DnrServiceError.PERMISSION_DENIED, it.message, listOf(it))
        }
        hostAccessIssue(sessionRules, authority, "\$")?.let {
            return failClosed(extensionId, DnrServiceError.PERMISSION_DENIED, it.message, listOf(it))
        }

        val staged = when (val result = stageStatic(extension, declarations, enabled, disabled, authority)) {
            is DnrServiceResult.Failure ->
                return failClosed(extensionId, result.error, result.message, result.issues)
            is DnrServiceResult.Success -> result.value
        }

        val activeMap = activeMap(extensionId, dynamicRules, sessionRules, staged.filtered)
        when (val applied = store.replaceExtensionRules(extensionId, activeMap, installOrder)) {
            is DnrStoreResult.Rejected ->
                return failClosed(extensionId, DnrServiceError.STORE_REJECTED, "rule store rejected activation", applied.issues)
            is DnrStoreResult.Applied, is DnrStoreResult.AppliedBatch -> Unit
        }

        states[extensionId] = ActiveRules(
            installation = expected,
            extension = extension,
            declarations = declarations,
            enabledRulesetIds = enabled,
            enabledExplicit = persisted.enabledRulesetIds != null,
            disabledStaticRules = disabled.mapValues { it.value.toMutableSet() }.toMutableMap(),
            dynamicRaw = persisted.dynamicRules,
            dynamicRules = dynamicRules,
            sessionRaw = sessionRaw,
            sessionRules = sessionRules,
            declaredStaticRules = staged.declared.toMutableMap(),
            staticRules = staged.filtered.toMutableMap(),
        )
        DnrServiceResult.Success(
            DnrActivationResult(
                extensionId = extensionId,
                enabledRulesetIds = enabled.toList(),
                staticRuleCount = staged.filtered.values.sumOf { it.size },
                dynamicRuleCount = dynamicRules.size,
                sessionRuleCount = sessionRules.size,
                droppedRulesetIds = dropped,
            ),
        )
    }

    /** Removes an extension's rules and in-memory state but retains persisted dynamic rules. */
    fun deactivate(extensionId: String): Boolean = synchronized(lock) {
        states.remove(extensionId)
        store.removeExtension(extensionId)
    }

    /**
     * Whether an exact live installation currently has DNR authority. Used when constructing the
     * callable API surface; each operation still performs its own authorization check.
     */
    fun hasLivePermission(extensionId: String, installation: InstallationRef): Boolean = synchronized(lock) {
        val state = states[extensionId] ?: return false
        state.installation == installation && authorize(extensionId, state) is DnrServiceResult.Success
    }

    /** Removes the extension's rules, state and persisted dynamic document (uninstall path). */
    fun purge(extensionId: String): DnrServiceResult<Unit> = synchronized(lock) {
        deactivate(extensionId)
        val store = persistence ?: return DnrServiceResult.Success(Unit)
        return try {
            store.delete(extensionId)
            DnrServiceResult.Success(Unit)
        } catch (_: IOException) {
            DnrServiceResult.Failure(DnrServiceError.STORAGE_ERROR, "persisted declarativeNetRequest state cannot be deleted")
        }
    }

    // --- Query methods -----------------------------------------------------

    fun getDynamicRules(extensionId: String): DnrServiceResult<List<DnrRule>> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        DnrServiceResult.Success(state.dynamicRules)
    }

    fun getDynamicRulesJson(extensionId: String): DnrServiceResult<JsonArray> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        DnrServiceResult.Success(state.dynamicRaw)
    }

    fun getSessionRules(extensionId: String): DnrServiceResult<List<DnrRule>> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        DnrServiceResult.Success(state.sessionRules)
    }

    fun getSessionRulesJson(extensionId: String): DnrServiceResult<JsonArray> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        DnrServiceResult.Success(state.sessionRaw)
    }

    fun getEnabledRulesets(extensionId: String): DnrServiceResult<List<String>> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        DnrServiceResult.Success(state.declarations.filter { it.id in state.enabledRulesetIds }.map { it.id })
    }

    fun getDisabledRuleIds(extensionId: String, rulesetId: String): DnrServiceResult<List<Int>> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        if (state.declarations.none { it.id == rulesetId }) {
            return DnrServiceResult.Failure(DnrServiceError.UNKNOWN_RULESET, "unknown static ruleset '$rulesetId'")
        }
        DnrServiceResult.Success((state.disabledStaticRules[rulesetId] ?: emptySet()).sorted())
    }

    fun getAvailableStaticRuleCount(extensionId: String): DnrServiceResult<Int> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        val used = state.declaredStaticRules.values.sumOf { it.size }
        DnrServiceResult.Success((staticLimits.maxEnabledStaticRules - used).coerceAtLeast(0))
    }

    // --- Dynamic/session mutations ----------------------------------------

    /**
     * Applies `removeRuleIds` and `addRules` atomically to the extension's dynamic ruleset and
     * persists the merged validated rule JSON. A rejected update leaves both the active and
     * persisted rules unchanged.
     */
    fun updateDynamicRules(
        extensionId: String,
        removeRuleIds: Set<Int>,
        addRules: JsonArray,
    ): DnrServiceResult<Unit> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> Unit
        }
        validateRuleIds(removeRuleIds)?.let {
            return DnrServiceResult.Failure(DnrServiceError.INVALID_ARGUMENT, it)
        }
        val mergedRaw = mergeRaw(state.dynamicRaw, state.dynamicRules, removeRuleIds, addRules)
        val merged = when (val parsed = parseRawRules(mergedRaw, dynamicKey(extensionId))) {
            is DnrServiceResult.Failure -> return parsed
            is DnrServiceResult.Success -> parsed.value
        }
        if (merged.size + state.sessionRules.size > staticLimits.maxDynamicAndSessionRules) {
            return DnrServiceResult.Failure(
                DnrServiceError.LIMIT_EXCEEDED,
                "dynamic and session rules total ${merged.size + state.sessionRules.size}; " +
                    "limit is ${staticLimits.maxDynamicAndSessionRules}",
            )
        }
        when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> {
                hostAccessIssue(merged, authorized.value, "\$")?.let {
                    return DnrServiceResult.Failure(DnrServiceError.PERMISSION_DENIED, it.message, listOf(it))
                }
            }
        }

        val previousRaw = state.dynamicRaw
        val previousRules = state.dynamicRules
        when (val applied = store.replaceRuleset(dynamicKey(extensionId), merged)) {
            is DnrStoreResult.Rejected ->
                return DnrServiceResult.Failure(DnrServiceError.STORE_REJECTED, "rule store rejected update", applied.issues)
            is DnrStoreResult.Applied, is DnrStoreResult.AppliedBatch -> Unit
        }
        val saved = persist(
            extensionId,
            dynamicRules = mergedRaw,
            enabled = state.enabledRulesetIds,
            enabledExplicit = state.enabledExplicit,
            disabled = state.disabledStaticRules,
        )
        if (!saved) {
            store.replaceRuleset(dynamicKey(extensionId), previousRules)
            state.dynamicRaw = previousRaw
            state.dynamicRules = previousRules
            return DnrServiceResult.Failure(DnrServiceError.STORAGE_ERROR, "dynamic rules could not be persisted")
        }
        state.dynamicRaw = mergedRaw
        state.dynamicRules = merged
        DnrServiceResult.Success(Unit)
    }

    /**
     * Applies a session-rule delta. Session rules are deliberately memory-only: a new service
     * instance (new browser session) starts with none.
     */
    fun updateSessionRules(
        extensionId: String,
        removeRuleIds: Set<Int>,
        addRules: JsonArray,
    ): DnrServiceResult<Unit> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        val authority = when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> authorized.value
        }
        validateRuleIds(removeRuleIds)?.let {
            return DnrServiceResult.Failure(DnrServiceError.INVALID_ARGUMENT, it)
        }
        val mergedRaw = mergeRaw(state.sessionRaw, state.sessionRules, removeRuleIds, addRules)
        val merged = when (val parsed = parseRawRules(mergedRaw, sessionKey(extensionId))) {
            is DnrServiceResult.Failure -> return parsed
            is DnrServiceResult.Success -> parsed.value
        }
        if (merged.size + state.dynamicRules.size > staticLimits.maxDynamicAndSessionRules) {
            return DnrServiceResult.Failure(
                DnrServiceError.LIMIT_EXCEEDED,
                "dynamic and session rules total ${merged.size + state.dynamicRules.size}; " +
                    "limit is ${staticLimits.maxDynamicAndSessionRules}",
            )
        }
        hostAccessIssue(merged, authority, "\$")?.let {
            return DnrServiceResult.Failure(DnrServiceError.PERMISSION_DENIED, it.message, listOf(it))
        }
        when (val applied = store.replaceRuleset(sessionKey(extensionId), merged)) {
            is DnrStoreResult.Rejected ->
                return DnrServiceResult.Failure(DnrServiceError.STORE_REJECTED, "rule store rejected update", applied.issues)
            is DnrStoreResult.Applied, is DnrStoreResult.AppliedBatch -> Unit
        }
        state.sessionRaw = mergedRaw
        state.sessionRules = merged
        DnrServiceResult.Success(Unit)
    }

    /**
     * Changes the enabled static rulesets and reloads enabled static rules from the supplied
     * installation revision. All new rulesets are parsed before any state is committed.
     */
    fun updateEnabledRulesets(
        extension: InstalledExtension,
        enableRulesetIds: Set<String>,
        disableRulesetIds: Set<String>,
    ): DnrServiceResult<List<String>> = synchronized(lock) {
        val extensionId = extension.id
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        if (enableRulesetIds.any { it in disableRulesetIds }) {
            return DnrServiceResult.Failure(
                DnrServiceError.INVALID_ARGUMENT,
                "a ruleset cannot be enabled and disabled in the same call",
            )
        }
        val authority = when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> authorized.value
        }
        val supplied = InstallationRef(extension.identity, extension.generation)
        if (state.installation != supplied || authority.installation != supplied) {
            return DnrServiceResult.Failure(
                DnrServiceError.STALE_INSTALLATION,
                "installation revision does not match the activated rules",
            )
        }
        val declared = state.declarations.mapTo(linkedSetOf()) { it.id }
        val unknown = (enableRulesetIds + disableRulesetIds).filterNot { it in declared }
        if (unknown.isNotEmpty()) {
            return DnrServiceResult.Failure(
                DnrServiceError.UNKNOWN_RULESET,
                "unknown static ruleset ids: ${unknown.sorted().joinToString(",")}",
            )
        }

        val target = state.enabledRulesetIds.toMutableSet()
        target.removeAll(disableRulesetIds)
        target.addAll(enableRulesetIds)
        val enabled = state.declarations.filter { it.id in target }.mapTo(linkedSetOf()) { it.id }

        val staged = when (val result = stageStatic(extension, state.declarations, enabled, state.disabledStaticRules, authority)) {
            is DnrServiceResult.Failure -> return result
            is DnrServiceResult.Success -> result.value
        }
        val previousMap = activeMap(extensionId, state.dynamicRules, state.sessionRules, state.staticRules)
        val newMap = activeMap(extensionId, state.dynamicRules, state.sessionRules, staged.filtered)
        when (val applied = store.replaceExtensionRules(extensionId, newMap)) {
            is DnrStoreResult.Rejected ->
                return DnrServiceResult.Failure(DnrServiceError.STORE_REJECTED, "rule store rejected ruleset update", applied.issues)
            is DnrStoreResult.Applied, is DnrStoreResult.AppliedBatch -> Unit
        }
        val saved = persist(
            extensionId,
            dynamicRules = state.dynamicRaw,
            enabled = enabled,
            enabledExplicit = true,
            disabled = state.disabledStaticRules,
        )
        if (!saved) {
            store.replaceExtensionRules(extensionId, previousMap)
            return DnrServiceResult.Failure(DnrServiceError.STORAGE_ERROR, "enabled rulesets could not be persisted")
        }
        state.enabledRulesetIds = enabled
        state.enabledExplicit = true
        state.declaredStaticRules = staged.declared.toMutableMap()
        state.staticRules = staged.filtered.toMutableMap()
        DnrServiceResult.Success(enabled.toList())
    }

    /** Uses the installation snapshot bound by [activate] for the WebExtensions API route. */
    fun updateEnabledRulesets(
        extensionId: String,
        enableRulesetIds: Set<String>,
        disableRulesetIds: Set<String>,
    ): DnrServiceResult<List<String>> {
        val extension = synchronized(lock) { states[extensionId]?.extension }
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        return updateEnabledRulesets(extension, enableRulesetIds, disableRulesetIds)
    }

    /**
     * Disables or re-enables individual rules inside an enabled static ruleset. Disabled IDs are
     * persisted and filtered from the active rule set without reparsing the package resource.
     */
    fun updateStaticRules(
        extensionId: String,
        rulesetId: String,
        disableRuleIds: Set<Int>,
        enableRuleIds: Set<Int>,
    ): DnrServiceResult<Unit> = synchronized(lock) {
        val state = states[extensionId]
            ?: return DnrServiceResult.Failure(DnrServiceError.NOT_ACTIVATED, "extension rules are not activated")
        val authority = when (val authorized = authorize(extensionId, state)) {
            is DnrServiceResult.Failure -> return authorized
            is DnrServiceResult.Success -> authorized.value
        }
        if (rulesetId !in state.enabledRulesetIds || state.declarations.none { it.id == rulesetId }) {
            return DnrServiceResult.Failure(
                DnrServiceError.UNKNOWN_RULESET,
                "static ruleset '$rulesetId' is not declared and enabled",
            )
        }
        if (disableRuleIds.any { it in enableRuleIds }) {
            return DnrServiceResult.Failure(
                DnrServiceError.INVALID_ARGUMENT,
                "a rule cannot be disabled and enabled in the same call",
            )
        }
        validateRuleIds(disableRuleIds)?.let {
            return DnrServiceResult.Failure(DnrServiceError.INVALID_ARGUMENT, it)
        }
        validateRuleIds(enableRuleIds)?.let {
            return DnrServiceResult.Failure(DnrServiceError.INVALID_ARGUMENT, it)
        }
        val current = state.disabledStaticRules[rulesetId] ?: mutableSetOf()
        val updated = current.toMutableSet()
        updated.removeAll(enableRuleIds)
        updated.addAll(disableRuleIds)
        if (updated.size > staticLimits.maxDisabledRuleIdsPerRuleset) {
            return DnrServiceResult.Failure(
                DnrServiceError.LIMIT_EXCEEDED,
                "ruleset '$rulesetId' would have ${updated.size} disabled rules; " +
                    "limit is ${staticLimits.maxDisabledRuleIdsPerRuleset}",
            )
        }

        val declaredRules = state.declaredStaticRules[rulesetId].orEmpty()
        val filtered = state.staticRules.toMutableMap()
        filtered[rulesetId] = declaredRules.filterNot { it.id in updated }
        val previousMap = activeMap(extensionId, state.dynamicRules, state.sessionRules, state.staticRules)
        val newMap = activeMap(extensionId, state.dynamicRules, state.sessionRules, filtered)
        when (val applied = store.replaceExtensionRules(extensionId, newMap)) {
            is DnrStoreResult.Rejected ->
                return DnrServiceResult.Failure(DnrServiceError.STORE_REJECTED, "rule store rejected static update", applied.issues)
            is DnrStoreResult.Applied, is DnrStoreResult.AppliedBatch -> Unit
        }
        val persistedDisabled = state.disabledStaticRules.mapValues { it.value.toSet() }.toMutableMap()
        persistedDisabled[rulesetId] = updated
        val saved = persist(
            extensionId,
            dynamicRules = state.dynamicRaw,
            enabled = state.enabledRulesetIds,
            enabledExplicit = state.enabledExplicit,
            disabled = persistedDisabled,
        )
        if (!saved) {
            store.replaceExtensionRules(extensionId, previousMap)
            return DnrServiceResult.Failure(DnrServiceError.STORAGE_ERROR, "static rule selection could not be persisted")
        }
        state.disabledStaticRules[rulesetId] = updated
        state.staticRules = filtered
        DnrServiceResult.Success(Unit)
    }

    /** Evaluates a trusted request against all live, authorized rules. */
    fun evaluate(request: RequestDetails): DnrDecision = engine.decide(request)

    // --- Internals ---------------------------------------------------------

    private fun liveAuthority(extensionId: String): DnrExtensionAuthority? = try {
        access(extensionId)
    } catch (_: Exception) {
        null
    }

    private fun authorize(
        extensionId: String,
        state: ActiveRules,
    ): DnrServiceResult<DnrExtensionAuthority> {
        val authority = liveAuthority(extensionId)
            ?: return DnrServiceResult.Failure(DnrServiceError.UNAUTHORIZED, "no live authorization for this extension")
        if (!authority.enabled || !authority.hasPermission) {
            return DnrServiceResult.Failure(DnrServiceError.PERMISSION_DENIED, "declarativeNetRequest is not granted")
        }
        if (authority.installation != state.installation) {
            return DnrServiceResult.Failure(
                DnrServiceError.STALE_INSTALLATION,
                "authority is bound to a different installation generation",
            )
        }
        return DnrServiceResult.Success(authority)
    }

    private data class StaticStage(
        /** All rules in enabled rulesets, before per-rule disabling. */
        val declared: Map<String, List<DnrRule>>,
        /** Rules that currently participate in matching. */
        val filtered: Map<String, List<DnrRule>>,
    )

    private fun stageStatic(
        extension: InstalledExtension,
        declarations: List<DeclaredStaticRuleset>,
        enabled: Set<String>,
        disabled: Map<String, Set<Int>>,
        authority: DnrExtensionAuthority,
    ): DnrServiceResult<StaticStage> {
        val declaredRules = LinkedHashMap<String, List<DnrRule>>()
        for (declaration in declarations) {
            if (declaration.id !in enabled) continue
            val key = RulesetKey(extension.id, RulesetSource.STATIC, declaration.id)
            when (val result = DnrStaticRulesets.loadRuleset(extension, declaration, key, limits, staticLimits)) {
                is DnrRulesetResult.Rejected -> {
                    val prefix = "\$.declarative_net_request.rule_resources[${declaration.manifestIndex}]"
                    val issues = result.issues.map { issue ->
                        issue.copy(path = prefix + issue.path.removePrefix("$"))
                    }
                    return DnrServiceResult.Failure(
                        DnrServiceError.INVALID_ARGUMENT,
                        "static ruleset '${declaration.id}' rejected",
                        issues,
                    )
                }
                is DnrRulesetResult.Accepted -> declaredRules[declaration.id] = result.ruleset.rules
            }
            hostAccessIssue(
                declaredRules.getValue(declaration.id),
                authority,
                "\$.declarative_net_request.rule_resources[${declaration.manifestIndex}]",
            )?.let { issue ->
                return DnrServiceResult.Failure(
                    DnrServiceError.PERMISSION_DENIED,
                    "static ruleset '${declaration.id}' requires host access",
                    listOf(issue),
                )
            }
        }
        val total = declaredRules.values.sumOf { it.size }
        if (total > staticLimits.maxEnabledStaticRules) {
            return DnrServiceResult.Failure(
                DnrServiceError.LIMIT_EXCEEDED,
                "enabled static rules total $total; limit is ${staticLimits.maxEnabledStaticRules}",
            )
        }
        val filtered = LinkedHashMap<String, List<DnrRule>>()
        for ((rulesetId, rules) in declaredRules) {
            val off = disabled[rulesetId].orEmpty()
            filtered[rulesetId] = if (off.isEmpty()) rules else rules.filterNot { it.id in off }
        }
        return DnrServiceResult.Success(StaticStage(declaredRules, filtered))
    }

    private fun parseRawRules(
        raw: JsonArray,
        key: RulesetKey,
    ): DnrServiceResult<List<DnrRule>> = when (val parsed = DnrRuleParser.parse(raw.toString(), key, limits)) {
        is DnrRulesetResult.Rejected -> DnrServiceResult.Failure(
            DnrServiceError.INVALID_ARGUMENT,
            "rule set rejected",
            parsed.issues,
        )
        is DnrRulesetResult.Accepted -> DnrServiceResult.Success(parsed.ruleset.rules)
    }

    private fun mergeRaw(
        currentRaw: JsonArray,
        currentRules: List<DnrRule>,
        removeRuleIds: Set<Int>,
        addRules: JsonArray,
    ): JsonArray {
        require(currentRaw.size == currentRules.size) { "raw rule cache is inconsistent" }
        val kept = ArrayList<kotlinx.serialization.json.JsonElement>(currentRaw.size + addRules.size)
        currentRaw.forEachIndexed { index, element ->
            if (currentRules[index].id !in removeRuleIds) kept.add(element)
        }
        kept.addAll(addRules)
        return JsonArray(kept)
    }

    private fun persist(
        extensionId: String,
        dynamicRules: JsonArray,
        enabled: Set<String>,
        enabledExplicit: Boolean,
        disabled: Map<String, Set<Int>>,
    ): Boolean {
        val target = persistence ?: return true
        return try {
            target.save(
                extensionId,
                DnrPersistedState(
                    dynamicRules = dynamicRules,
                    enabledRulesetIds = if (enabledExplicit) enabled else null,
                    disabledStaticRules = disabled,
                ),
            )
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun activeMap(
        extensionId: String,
        dynamic: List<DnrRule>,
        session: List<DnrRule>,
        statics: Map<String, List<DnrRule>>,
    ): Map<RulesetKey, List<DnrRule>> {
        val map = LinkedHashMap<RulesetKey, List<DnrRule>>()
        if (dynamic.isNotEmpty()) map[dynamicKey(extensionId)] = dynamic
        if (session.isNotEmpty()) map[sessionKey(extensionId)] = session
        for ((rulesetId, rules) in statics) {
            map[RulesetKey(extensionId, RulesetSource.STATIC, rulesetId)] = rules
        }
        return map
    }

    private fun failClosed(
        extensionId: String,
        error: DnrServiceError,
        message: String,
        issues: List<DnrIssue> = emptyList(),
    ): DnrServiceResult.Failure {
        states.remove(extensionId)
        store.removeExtension(extensionId)
        return DnrServiceResult.Failure(error, message, issues)
    }

    private fun hostAccessIssue(
        rules: List<DnrRule>,
        authority: DnrExtensionAuthority,
        pathPrefix: String,
    ): DnrIssue? {
        if (authority.hasHostAccess) return null
        val offending = rules.firstOrNull { it.action.requiresHostAccess() } ?: return null
        val actionName = when (offending.action) {
            is DnrAction.Redirect -> "redirect"
            is DnrAction.ModifyHeaders -> "modifyHeaders"
            else -> "unknown"
        }
        return DnrIssue(
            "$pathPrefix[${offending.id}]",
            DnrIssueCode.PERMISSION_DENIED,
            "rule ${offending.id} uses $actionName but host access is not granted",
        )
    }

    private fun validateRuleIds(ids: Set<Int>): String? {
        val invalid = ids.firstOrNull { it < 1 } ?: return null
        return "rule ids must be at least 1, got $invalid"
    }

    private fun dynamicKey(extensionId: String) = RulesetKey(extensionId, RulesetSource.DYNAMIC, null)

    private fun sessionKey(extensionId: String) = RulesetKey(extensionId, RulesetSource.SESSION, null)

    private class ActiveRules(
        val installation: InstallationRef,
        val extension: InstalledExtension,
        val declarations: List<DeclaredStaticRuleset>,
        var enabledRulesetIds: LinkedHashSet<String>,
        var enabledExplicit: Boolean,
        val disabledStaticRules: MutableMap<String, MutableSet<Int>>,
        var dynamicRaw: JsonArray,
        var dynamicRules: List<DnrRule>,
        var sessionRaw: JsonArray,
        var sessionRules: List<DnrRule>,
        var declaredStaticRules: MutableMap<String, List<DnrRule>>,
        var staticRules: MutableMap<String, List<DnrRule>>,
    )
}
