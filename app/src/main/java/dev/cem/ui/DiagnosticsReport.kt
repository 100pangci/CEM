package dev.cem.ui

import dev.cem.contract.CapabilityRecord
import dev.cem.contract.HostCapability
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** PackageManager result. Visibility is separate from CEM host attachment. */
internal data class ChromeInstallInfo(
    val packageName: String,
    val visible: Boolean,
    val versionName: String?,
    val versionCode: Long?,
)

internal data class DiagnosticHost(
    val apiVersion: Int,
    val chromeVersion: String,
    val chromeVersionCode: Long,
    val split: String,
    val adapter: String,
    val menu: String,
    val lastError: String?,
    val adapterEvidence: String = "NONE",
    val cacheState: String = "BYPASS",
    val adapterStates: Map<String, String> = emptyMap(),
    /** Bounded per-anchor structural report from the adaptive engine; empty when not scanned. */
    val anchorDiagnostics: String = "",
)

/**
 * Extension data is reduced to counts and capability enums. Extension IDs,
 * names and site rules are deliberately not exportable.
 */
internal data class DiagnosticExtensionSummary(
    val manifestVersion: Int,
    val enabled: Boolean,
    val requestedPermissions: Set<String>,
    val grantedPermissions: Set<String>,
)

internal data class DiagnosticsSnapshot(
    val generatedAt: String,
    val appPackage: String,
    val appVersionName: String,
    val appVersionCode: Long,
    val debugBuild: Boolean,
    val androidRelease: String,
    val sdkInt: Int,
    val abis: List<String>,
    val host: DiagnosticHost?,
    val chrome: ChromeInstallInfo,
    val extensions: List<DiagnosticExtensionSummary>,
    val lastError: String?,
    val nativeCrxIdSelfTest: String = "NOT_RUN",
    val capabilities: Map<HostCapability, CapabilityRecord> = emptyMap(),
)

/**
 * Builds the exported diagnostics document from observed facts only. It never
 * includes extension identifiers, names, site rules, device model, import
 * tokens, SAF URIs, extension file content or unverified success claims.
 */
internal object DiagnosticsReport {
    private const val DIAGNOSTICS_CHARS = 8_192
    private const val DIAGNOSTICS_LINES = 128
    private val json = Json { prettyPrint = true }

    fun render(snapshot: DiagnosticsSnapshot): String {
        val root = buildJsonObject {
            put("schema", "cem.diagnostics/2")
            put("generatedAt", snapshot.generatedAt)
            putJsonObject("app") {
                put("package", snapshot.appPackage)
                put("versionName", snapshot.appVersionName)
                put("versionCode", snapshot.appVersionCode)
                put("debugBuild", snapshot.debugBuild)
            }
            putJsonObject("device") {
                put("androidRelease", snapshot.androidRelease)
                put("sdkInt", snapshot.sdkInt)
                putJsonArray("abis") { snapshot.abis.forEach { add(it) } }
            }
            putJsonObject("host") {
                val host = snapshot.host
                put("reported", host != null)
                if (host == null) {
                    put("status", "NOT_REPORTED")
                } else {
                    put("apiVersion", host.apiVersion)
                    put("chromeVersion", host.chromeVersion)
                    put("chromeVersionCode", host.chromeVersionCode)
                    put("split", host.split)
                    put("adapter", host.adapter)
                    put("adapterEvidence", host.adapterEvidence)
                    put("bindingCache", host.cacheState)
                    putJsonObject("adapterStates") {
                        host.adapterStates.toSortedMap().forEach { (kind, status) -> put(kind, status) }
                    }
                    if (host.anchorDiagnostics.isNotEmpty()) {
                        putJsonArray("anchorDiagnostics") {
                            host.anchorDiagnostics
                                .take(DIAGNOSTICS_CHARS)
                                .lineSequence()
                                .filter { it.isNotBlank() }
                                .take(DIAGNOSTICS_LINES)
                                .forEach { add(it) }
                        }
                    }
                    put("menu", host.menu)
                    if (host.lastError == null) {
                        put("lastError", JsonNull)
                    } else {
                        put("lastError", host.lastError)
                    }
                }
            }
            putJsonObject("chromeInstallation") {
                put("source", "PackageManager")
                put("package", snapshot.chrome.packageName)
                put("visible", snapshot.chrome.visible)
                snapshot.chrome.versionName?.let { put("versionName", it) }
                snapshot.chrome.versionCode?.let { put("versionCode", it) }
                put("meansCemAttached", false)
            }
            putJsonObject("runtime") {
                put("implementation", "LOCAL_OFFLINE_MV3_SUBSET")
                put("productionHostCapabilities", "UNVERIFIED")
                put("injectionTiming", "UNVERIFIED")
                put("androidChromeExecution", false)
                put("nativeCrxIdSelfTest", snapshot.nativeCrxIdSelfTest)
                putJsonObject("capabilities") {
                    snapshot.capabilities.forEach { (capability, record) ->
                        putJsonObject(capability.name) {
                            put("implementation", record.implementation.name)
                            put("host", record.host.name)
                        }
                    }
                }
                put("extensionCount", snapshot.extensions.size)
                put("enabledCount", snapshot.extensions.count { it.enabled })
                putJsonObject("manifestVersionCounts") {
                    snapshot.extensions
                        .groupingBy { it.manifestVersion }
                        .eachCount()
                        .toSortedMap()
                        .forEach { (version, count) -> put(version.toString(), count) }
                }
                putJsonObject("requestedPermissionCounts") {
                    snapshot.extensions
                        .flatMap { it.requestedPermissions }
                        .groupingBy { if (it == "storage") it else "OTHER" }
                        .eachCount()
                        .toSortedMap()
                        .forEach { (permission, count) -> put(permission, count) }
                }
                putJsonObject("grantedPermissionCounts") {
                    snapshot.extensions
                        .flatMap { it.grantedPermissions }
                        .groupingBy { it }
                        .eachCount()
                        .toSortedMap()
                        .forEach { (permission, count) -> put(permission, count) }
                }
                if (snapshot.lastError == null) {
                    put("lastError", JsonNull)
                } else {
                    put("lastError", snapshot.lastError)
                }
            }
            putJsonArray("boundaries") {
                add("Local implementation and Chrome host availability are tracked separately.")
                add("Injection timing is unverified; document_start, document_end and document_idle are not claimed.")
                add("The CEM app can install extensions only into its private local snapshots.")
                add("Android Chrome cannot execute extensions through CEM.")
                add("Chrome installation is a PackageManager fact and does not imply CEM attachment.")
            }
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }
}
