package dev.cem.runtime

import dev.cem.bridge.rpc.DocumentKey
import dev.cem.bridge.rpc.ExtensionInstallation
import dev.cem.bridge.rpc.FrameKey
import dev.cem.bridge.rpc.HostContextTable
import dev.cem.bridge.rpc.HostIngress
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.LeaseGrant
import dev.cem.bridge.rpc.LeaseHandle
import dev.cem.bridge.rpc.ProfileKey
import dev.cem.bridge.rpc.RpcJsonPreScan
import dev.cem.bridge.rpc.RpcJsonPreScanResult
import dev.cem.bridge.rpc.RpcPermissionGate
import dev.cem.bridge.rpc.TransportSessionId
import dev.cem.bridge.rpc.World
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.manifest.ContentScriptMatcher
import dev.cem.runtime.manifest.ExtensionManifest
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StoragePartition
import dev.cem.runtime.storage.StorageQuotaExceededException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.Json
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
    private val installed = registry.summarize { it.runtimeRevision() }.associateByTo(linkedMapOf()) { it.identity.extensionId }
    private val documents = linkedMapOf<RuntimeDocument, ActiveDocument>()
    private val endpoints = linkedMapOf<RuntimeEndpoint, ActiveEndpoint>()
    private val boundContexts = hashSetOf<Pair<TransportSessionId, UUID>>()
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
            if (sameFrame.value.observation.document == observation.document) return sameFrame.key
            closeDocument(sameFrame.key)
        }
        if (documents.size >= MAX_DOCUMENTS) return null
        return RuntimeDocument().also { handle ->
            documents[handle] = ActiveDocument(observation, installed.values.filter { it.enabled }.map { it.identity })
        }
    }

    /** No catch-up: a missed start/end is never run as part of a later phase. */
    @Synchronized
    fun phase(document: RuntimeDocument, phase: RunAt): ScheduleResult {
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
                batches += ScriptBatch(endpoint, paths.map { ScriptSource(it, snapshot.readText(it)) })
            }
        }
        return ScheduleResult(batches, unavailable)
    }

    @Synchronized
    fun closeDocument(document: RuntimeDocument) {
        val active = documents.remove(document) ?: return
        active.endpoints.values.forEach(::dropEndpoint)
    }

    @Synchronized
    fun closeSession(session: TransportSessionId) {
        documents.filterValues { it.observation.session == session }.keys.toList().forEach(::closeDocument)
        contexts.revokeSession(session)
    }

    /** Called only after the adapter has identified the isolated execution context. */
    @Synchronized
    fun bind(endpoint: RuntimeEndpoint, context: RuntimeContext, world: World): Boolean {
        val active = endpoints[endpoint] ?: return false
        val binding = active.binding
        if (world != World.ISOLATED || context.session != binding.session ||
            context.frame != binding.frame || context.document != binding.document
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
    override fun close() {
        if (closed) return
        closed = true
        documents.clear()
        endpoints.clear()
        boundContexts.clear()
        contexts.close()
    }

    private fun replace(extension: InstalledExtension): InstalledExtension {
        val previous = installed[extension.id]
        if (previous != null && previous.identity == extension.identity && previous.generation == extension.generation) {
            return extension
        }
        installed[extension.id] = extension.runtimeRevision()
        previous?.let { revoke(it.identity) }
        if (extension.enabled) check(contexts.registerInstallation(extension.identity))
        return extension
    }

    // Retain parsed metadata only. A 64-entry registry must not retain 64 decompressed packages.
    private fun InstalledExtension.runtimeRevision() = Revision(identity, generation, enabled, manifest, manifestJson, grantedPermissions)

    private data class Revision(
        val identity: ExtensionInstallation,
        val generation: Long,
        val enabled: Boolean,
        val manifest: ExtensionManifest,
        val manifestJson: JsonObject,
        val grantedPermissions: Set<String>,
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
        val binding = LeaseBinding(observation.session, observation.frame, observation.document, observation.profile, extension.identity)
        return RuntimeEndpoint().also { endpoint ->
            document.endpoints[extension.identity] = endpoint
            endpoints[endpoint] = ActiveEndpoint(
                binding, extension, StoragePartition(observation.stableProfileId, extension.identity.extensionId),
            )
        }
    }

    private fun handle(active: ActiveEndpoint, wire: String): ApiReply {
        if (wire.length > MAX_RPC_CHARS) return failure("LIMIT_EXCEEDED")
        if (RpcJsonPreScan.scan(wire, MAX_RPC_DEPTH) != RpcJsonPreScanResult.Ok) return failure("MALFORMED_REQUEST")
        val request = try { Json.parseToJsonElement(wire) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return failure("MALFORMED_REQUEST")
        if (request.keys != REQUEST_KEYS) return failure("MALFORMED_REQUEST")
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return failure("MALFORMED_REQUEST")
        val args = request["args"] as? JsonArray ?: return failure("MALFORMED_REQUEST")
        if (method !in STORAGE_METHODS) return failure("METHOD_NOT_ALLOWED")
        if (!active.storageAllowed) return failure("PERMISSION_DENIED")
        val partition = active.partition
        return try {
            when (method) {
                "storage.local.get" -> if (args.size <= 1) success(storage.get(partition, args.firstOrNull() ?: JsonNull)) else badArguments()
                "storage.local.getBytesInUse" -> if (args.size <= 1) success(JsonPrimitive(storage.getBytesInUse(partition, args.firstOrNull() ?: JsonNull))) else badArguments()
                "storage.local.set" -> (args.singleOrNull() as? JsonObject)?.let { changes(active, storage.set(partition, it)) } ?: badArguments()
                "storage.local.remove" -> args.singleOrNull()?.let { changes(active, storage.remove(partition, it)) } ?: badArguments()
                "storage.local.clear" -> if (args.isEmpty()) changes(active, storage.clear(partition)) else badArguments()
                else -> failure("METHOD_NOT_ALLOWED")
            }
        } catch (_: IllegalArgumentException) {
            badArguments()
        } catch (_: StorageQuotaExceededException) {
            failure("QUOTA_EXCEEDED")
        } catch (_: IOException) {
            failure("STORAGE_ERROR")
        }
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

    private class ActiveEndpoint(val binding: LeaseBinding, val extension: Revision, val partition: StoragePartition) {
        var authority: Authority? = null
        val storageAllowed: Boolean get() = "storage" in extension.grantedPermissions
    }

    private companion object {
        const val MAX_DOCUMENTS = 1024
        const val MAX_URL_CHARS = 8192
        const val MAX_RPC_CHARS = 65_536
        const val MAX_RPC_DEPTH = 32
        val REQUEST_KEYS = setOf("method", "args")
        val STORAGE_METHODS = setOf("storage.local.get", "storage.local.getBytesInUse", "storage.local.set", "storage.local.remove", "storage.local.clear")
        fun badArguments() = failure("INVALID_ARGUMENTS")
        fun failure(code: String) = ApiReply(buildJsonObject { put("error", code) })
        fun success(value: JsonElement = JsonNull) = ApiReply(buildJsonObject { put("value", value) })
        fun LeaseHandle.ingress(world: World) = HostIngress(
            leaseId, world, binding.session, binding.frame, binding.document, binding.profile, binding.installation,
        )
    }
}
