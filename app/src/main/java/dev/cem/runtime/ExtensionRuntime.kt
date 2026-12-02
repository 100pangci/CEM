package dev.cem.runtime

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.bridge.rpc.HostContextTable
import dev.cem.bridge.rpc.HostIngress
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.LeaseGrant
import dev.cem.bridge.rpc.LeaseHandle
import dev.cem.contract.ProfileKey
import dev.cem.bridge.rpc.RpcPermissionGate
import dev.cem.contract.TransportSessionId
import dev.cem.contract.World
import dev.cem.runtime.api.ApiDispatcher
import dev.cem.runtime.api.ApiOperation
import dev.cem.runtime.api.ApiResult
import dev.cem.runtime.api.ApiRoute
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.ContentScriptMatcher
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.permissions.PermissionManager
import dev.cem.runtime.resource.ResourceManager
import dev.cem.runtime.resource.resourceSnapshot
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StoragePartition
import dev.cem.runtime.storage.StorageQuotaExceededException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only trusted hosts construct observations. The stable partition is not a browser session ID. */
internal data class DocumentObservation(
    val session: TransportSessionId,
    val profile: ProfileKey,
    val frame: FrameKey,
    val document: DocumentKey,
    val stableProfileId: UUID,
    val url: String,
    val isMainFrame: Boolean,
)

internal class RuntimeDocument
internal class RuntimeEndpoint

/** A trusted adapter assigns one key to each execution context in its session. Not a wire field. */
internal data class RuntimeContext(
    val session: TransportSessionId,
    val profile: ProfileKey,
    val frame: FrameKey,
    val document: DocumentKey,
    val instance: UUID,
) {
    val uniqueInSession: Pair<TransportSessionId, UUID> get() = session to instance
}

internal data class ScriptBatch(val endpoint: RuntimeEndpoint, val files: List<ScriptSource>)
internal data class ScriptSource(val path: String, val text: String)
internal data class TimingUnavailable(val extensionId: String, val scriptIndex: Int, val timing: RunAt)
internal data class ScheduleResult(
    val batches: List<ScriptBatch> = emptyList(),
    val unavailable: List<TimingUnavailable> = emptyList(),
)

internal data class ApiMetadata(
    val id: String,
    val installationId: String,
    val generation: Long,
    val version: String,
    val manifestText: String,
    val storageAllowed: Boolean,
)
internal data class ApiEvent(val destination: RuntimeEndpoint, val name: String, val arguments: JsonArray)
internal data class ApiReply(val wire: JsonObject, val events: List<ApiEvent> = emptyList())

/**
 * Single-owner extension runtime. This class has no browser hooks, sockets, or process access.
 * A host must vouch for each document, isolated execution context, endpoint and exact phase.
 * Nothing in runtime payloads can select a profile, extension, frame, document or endpoint.
 */
internal class ExtensionRuntime(
    private val registry: InstallationStore,
    private val storage: LocalStorage,
    verifiedTimings: Set<RunAt>,
    private val contexts: HostContextTable = HostContextTable(),
) : AutoCloseable {
    private val timings = verifiedTimings.toSet()
    private val gate = RpcPermissionGate(contexts)
    private val permissions = PermissionManager()
    private val dispatcher = ApiDispatcher(
        listOf(
            storageRoute("get", 0..1) { partition, args -> ApiResult.Value(storage.get(partition, args.firstOrNull() ?: JsonNull)) },
            storageRoute("getKeys", 0..0) { partition, _ ->
                ApiResult.Value(JsonArray(storage.getKeys(partition).map(::JsonPrimitive)))
            },
            storageRoute("getBytesInUse", 0..1) { partition, args ->
                ApiResult.Value(JsonPrimitive(storage.getBytesInUse(partition, args.firstOrNull() ?: JsonNull)))
            },
            storageRoute("set", 1..1) { partition, args ->
                val values = args[0] as? JsonObject ?: throw IllegalArgumentException("expected a storage object")
                ApiResult.StorageChanged(storage.set(partition, values))
            },
            storageRoute("remove", 1..1) { partition, args -> ApiResult.StorageChanged(storage.remove(partition, args[0])) },
            storageRoute("clear", 0..0) { partition, _ -> ApiResult.StorageChanged(storage.clear(partition)) },
        ),
        hasGrant = { authority, permission -> permissions.allowsApi(authority.scope, authority.extension.permissions, permission) },
    )
    private val installed = registry.summarize { it.runtimeRevision() }.associateByTo(linkedMapOf()) { it.identity.extensionId }
    private val documents = linkedMapOf<RuntimeDocument, ActiveDocument>()
    private val endpoints = linkedMapOf<RuntimeEndpoint, ActiveEndpoint>()
    private val boundContexts = hashSetOf<Pair<TransportSessionId, UUID>>()
    private val resources = ResourceManager(
        catalog = { _, id -> try { registry.get(id).resourceSnapshot() } catch (_: IOException) { null } },
        liveExtension = { scope -> endpoints.any { (endpoint, active) -> active.scope == scope && isLive(endpoint) } },
        liveWebDocument = { false }, // A regular web principal requires an independent trusted adapter.
    )
    private var closed = false

    init {
        installed.values.filter { it.enabled }.forEach { check(contexts.registerInstallation(it.identity)) }
    }

    @Synchronized
    fun installZip(input: InputStream, permissions: Set<String> = emptySet(), updateId: String? = null): InstalledExtension {
        check(!closed)
        return replace(registry.installZip(input, permissions, updateId))
    }

    @Synchronized
    fun installUnpacked(directory: Path, permissions: Set<String> = emptySet(), updateId: String? = null): InstalledExtension {
        check(!closed)
        return replace(registry.installUnpacked(directory, permissions, updateId))
    }

    fun registeredApiMethods(): Set<String> = dispatcher.registeredMethods()

    /** Commit precisely the package already previewed by the management owner. */
    @Synchronized
    fun installPrepared(prepared: InstallationStore.Prepared, grants: Set<String>, updateId: String?): InstalledExtension {
        check(!closed)
        return replace(registry.installPrepared(prepared, grants, updateId))
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): InstalledExtension {
        check(!closed)
        return replace(registry.setEnabled(id, enabled))
    }

    /** Permission edits revoke the old endpoint authority; current documents are not replayed. */
    @Synchronized
    fun revokeStorage(id: String): InstalledExtension {
        check(!closed)
        val previous = registry.get(id)
        if ("storage" !in previous.grantedPermissions) return previous
        return replace(registry.setGrantedPermissions(id, previous.grantedPermissions - "storage"))
    }

    @Synchronized
    fun uninstall(id: String) {
        // Revoke first. On cleanup failure the installation stays disabled and removal can be retried.
        setEnabled(id, false)
        storage.purgeExtension(id)
        registry.uninstall(id)
        installed.remove(id)
    }

    @Synchronized
    fun openDocument(observation: DocumentObservation): RuntimeDocument? {
        if (closed || observation.profile.incognito || observation.url.length > MAX_URL_CHARS) return null
        if (documents.values.any { active ->
                val other = active.observation
                other.session == observation.session &&
                    (other.profile == observation.profile) != (other.stableProfileId == observation.stableProfileId)
            }
        ) return null
        val sameFrame = documents.entries.firstOrNull { (_, active) ->
            val other = active.observation
            other.session == observation.session && other.profile == observation.profile && other.frame == observation.frame
        }
        if (sameFrame != null) {
            if (sameFrame.value.observation.document == observation.document) {
                val previous = sameFrame.value.observation
                if (previous == observation.copy(url = previous.url) &&
                    previous.url.substringBefore('#') == observation.url.substringBefore('#')
                ) return sameFrame.key
                closeDocument(sameFrame.key)
                return null
            }
            closeDocument(sameFrame.key)
        }
        if (documents.size >= MAX_DOCUMENTS) return null
        return RuntimeDocument().also { handle ->
            documents[handle] = ActiveDocument(observation, installed.values.filter { it.enabled }.map { it.identity })
        }
    }

    /** No catch-up: a missed start/end is never run as part of a later phase. */
    @Synchronized
    fun phase(document: RuntimeDocument, phase: RunAt, maxScriptBytes: Long = MAX_PHASE_SCRIPT_BYTES): ScheduleResult {
        require(maxScriptBytes in 1..MAX_PHASE_SCRIPT_BYTES)
        var remaining = maxScriptBytes
        val active = documents[document] ?: return ScheduleResult()
        if (phase.ordinal <= active.latestPhase) return ScheduleResult()
        active.latestPhase = phase.ordinal
        val (batches, unavailable) = Pair(mutableListOf<ScriptBatch>(), mutableListOf<TimingUnavailable>())
        for (identity in active.eligible.toList()) {
            val extension = installed[identity.extensionId]?.takeIf { it.enabled && it.identity == identity } ?: continue
            val observation = active.observation
            val matched = ContentScriptMatcher.matchingScripts(extension.manifest, observation.url, observation.isMainFrame)
            val paths = mutableListOf<String>()
            extension.manifest.contentScripts.forEachIndexed { index, script ->
                if (script.runAt != phase || script !in matched) return@forEachIndexed
                if (phase !in timings) unavailable += TimingUnavailable(identity.extensionId, index, phase)
                else paths += script.js
            }
            if (paths.isEmpty()) continue
            val snapshot = try {
                registry.get(identity.extensionId).takeIf {
                    it.identity == identity && it.generation == extension.generation && it.enabled
                }
            } catch (_: IOException) {
                null
            }
            if (snapshot == null) {
                revoke(identity)
                continue
            }
            val endpoint = active.endpoints[identity] ?: createEndpoint(active, extension)
            if (endpoint != null && available(endpoint)) {
                for (path in paths) {
                    val size = snapshot.resourceSize(path) ?: throw InstallException(InstallFailure.NOT_FOUND, "script resource is missing")
                    remaining -= size
                    if (remaining < 0) {
                        closeDocument(document)
                        throw InstallException(InstallFailure.LIMIT_EXCEEDED, "script phase exceeds its transfer budget")
                    }
                }
                batches += ScriptBatch(endpoint, paths.map { ScriptSource(it, snapshot.readText(it)) })
            }
        }
        return ScheduleResult(batches, unavailable)
    }

    @Synchronized
    fun closeDocument(document: RuntimeDocument) {
        val active = documents.remove(document) ?: return
        val observation = active.observation
        permissions.revokeDocument(observation.session, observation.profile, observation.frame, observation.document)
        active.endpoints.values.forEach(::dropEndpoint)
    }

    @Synchronized
    fun closeSession(session: TransportSessionId) {
        documents.filterValues { it.observation.session == session }.keys.toList().forEach(::closeDocument)
        permissions.revokeSession(session)
        contexts.revokeSession(session)
    }

    /** Called only after the adapter has identified the isolated execution context. */
    @Synchronized
    fun bind(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World): Boolean {
        val active = endpoints[endpoint] ?: return false
        val binding = active.binding
        if (world != World.ISOLATED || context.session != binding.session ||
            context.profile != binding.profile || context.frame != binding.frame || context.document != binding.document
        ) return false
        val previous = active.authority
        if (previous != null) return previous.context == context && isLive(endpoint)
        if (context.uniqueInSession in boundContexts) return false
        val grant = contexts.provision(active.binding, world, HostContextTable.DEFAULT_MAX_LEASE_TTL_MILLIS)
        if (grant !is LeaseGrant.Granted) return false
        active.authority = Authority(context, grant.lease)
        boundContexts.add(context.uniqueInSession)
        return true
    }

    @Synchronized
    fun isLive(endpoint: RuntimeEndpoint): Boolean = endpoints[endpoint]?.authority?.let {
        gate.canDeliver(it.lease.ingress(World.ISOLATED))
    } == true

    @Synchronized
    fun metadata(endpoint: RuntimeEndpoint): ApiMetadata? = endpoints[endpoint]?.takeIf { available(endpoint) }?.let {
        ApiMetadata(
            id = it.extension.identity.extensionId,
            installationId = it.extension.identity.installationId,
            generation = it.extension.generation,
            version = it.extension.manifest.version.text,
            manifestText = it.extension.manifestJson.toString(),
            storageAllowed = it.storageAllowed,
        )
    }

    @Synchronized
    fun dispatch(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, rawRequest: String): ApiReply {
        val active = endpoints[endpoint] ?: return failure("INVALID_CONTEXT")
        val authority = active.authority?.takeIf { it.context == context } ?: return failure("INVALID_CONTEXT")
        return gate.withAuthorized(authority.lease.ingress(world), { failure(it.name) }) { binding ->
            if (binding.installation != active.extension.identity) failure("INVALID_CONTEXT")
            else handle(active, rawRequest)
        }
    }

    @Synchronized
    fun loadExtensionResource(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World, url: String): ResourceManager.Result {
        val active = endpoints[endpoint] ?: return ResourceManager.Result.Denied
        val authority = active.authority?.takeIf { it.context == context } ?: return ResourceManager.Result.Denied
        return gate.withAuthorized(authority.lease.ingress(world), { ResourceManager.Result.Denied }) { binding ->
            if (binding.installation != active.extension.identity) ResourceManager.Result.Denied
            else resources.load(ResourceManager.Requester.Extension(active.scope), url)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        documents.clear()
        endpoints.clear()
        boundContexts.clear()
        permissions.clear()
        contexts.close()
    }

    private fun replace(extension: InstalledExtension): InstalledExtension {
        val previous = installed[extension.id]
        if (previous != null && previous.identity == extension.identity && previous.generation == extension.generation) {
            return extension
        }
        installed[extension.id] = extension.runtimeRevision()
        previous?.let {
            permissions.revokeInstallation(it.permissions.installation)
            revoke(it.identity)
        }
        if (extension.enabled) check(contexts.registerInstallation(extension.identity))
        return extension
    }

    // Retain parsed metadata only. A 64-entry registry must not retain 64 decompressed packages.
    private fun InstalledExtension.runtimeRevision(): Revision {
        val permissions = PermissionManager.Snapshot(InstallationRef(identity, generation), manifest.permissions, grantedPermissions)
        return Revision(identity, generation, enabled, manifest, manifestJson, permissions)
    }

    private data class Revision(
        val identity: ExtensionInstallation,
        val generation: Long,
        val enabled: Boolean,
        val manifest: ExtensionManifest,
        val manifestJson: JsonObject,
        val permissions: PermissionManager.Snapshot,
    )

    private fun revoke(identity: ExtensionInstallation) {
        contexts.unregisterInstallation(identity)
        for (document in documents.values) {
            document.eligible.remove(identity)
            document.endpoints.remove(identity)?.let(::dropEndpoint)
        }
    }

    private fun available(endpoint: RuntimeEndpoint): Boolean =
        endpoints[endpoint]?.let { it.authority == null || isLive(endpoint) } == true

    private fun dropEndpoint(endpoint: RuntimeEndpoint) {
        endpoints.remove(endpoint)?.authority?.let {
            boundContexts.remove(it.context.uniqueInSession)
            contexts.revokeLease(it.lease.leaseId)
        }
    }

    private fun createEndpoint(document: ActiveDocument, extension: Revision): RuntimeEndpoint? {
        if (endpoints.size >= HostContextTable.DEFAULT_MAX_ACTIVE_LEASES) return null
        val observation = document.observation
        val scope = ExecutionScope(observation.session, observation.profile, observation.frame, observation.document, extension.permissions.installation)
        val binding = LeaseBinding(scope.session, scope.frame, scope.document, scope.profile, scope.installation.installation)
        return RuntimeEndpoint().also { endpoint ->
            document.endpoints[extension.identity] = endpoint
            endpoints[endpoint] = ActiveEndpoint(
                binding, scope, extension, StoragePartition(observation.stableProfileId, extension.identity.extensionId),
            )
        }
    }

    private fun storageRoute(
        method: String,
        arguments: IntRange,
        handler: (StoragePartition, JsonArray) -> ApiResult,
    ): ApiRoute<ActiveEndpoint> = ApiRoute("storage.local.$method", "storage", arguments, ApiOperation { authority, args ->
        handler(authority.partition, args)
    })

    private fun handle(active: ActiveEndpoint, wire: String): ApiReply = try {
        dispatcher.dispatch(active, wire, { failure(it) }) { authority, operation, args ->
            when (val result = operation.invoke(authority, args)) {
                is ApiResult.Value -> success(result.value)
                is ApiResult.StorageChanged -> changes(authority, result.changes)
            }
        }
    } catch (_: IllegalArgumentException) {
        failure("INVALID_ARGUMENTS")
    } catch (_: StorageQuotaExceededException) {
        failure("QUOTA_EXCEEDED")
    } catch (_: IOException) {
        failure("STORAGE_ERROR")
    }

    private fun changes(source: ActiveEndpoint, changes: JsonObject): ApiReply {
        if (changes.isEmpty()) return success()
        val args = JsonArray(listOf(changes, JsonPrimitive("local")))
        return success().copy(events = endpoints.mapNotNull { (endpoint, target) ->
            if (source.partition == target.partition && source.extension.identity == target.extension.identity &&
                target.storageAllowed && isLive(endpoint)
            ) ApiEvent(endpoint, "storage.onChanged", args) else null
        })
    }

    private class ActiveDocument(val observation: DocumentObservation, initial: List<ExtensionInstallation>) {
        val eligible = initial.toMutableSet()
        var latestPhase = -1
        val endpoints = mutableMapOf<ExtensionInstallation, RuntimeEndpoint>()
    }

    private data class Authority(val context: RuntimeContext, val lease: LeaseHandle)

    private inner class ActiveEndpoint(
        val binding: LeaseBinding,
        val scope: ExecutionScope,
        val extension: Revision,
        val partition: StoragePartition,
    ) {
        var authority: Authority? = null
        val storageAllowed: Boolean get() = permissions.allowsApi(scope, extension.permissions, "storage")
    }

    private companion object {
        const val MAX_DOCUMENTS = 1024
        const val MAX_PHASE_SCRIPT_BYTES = 256L * 1024
        const val MAX_URL_CHARS = 8192
        fun failure(code: String) = ApiReply(buildJsonObject { put("error", code) })
        fun success(value: JsonElement = JsonNull) = ApiReply(buildJsonObject { put("value", value) })
        fun LeaseHandle.ingress(world: World) = HostIngress(
            leaseId, world, binding.session, binding.frame, binding.document, binding.profile, binding.installation,
        )
    }
}
