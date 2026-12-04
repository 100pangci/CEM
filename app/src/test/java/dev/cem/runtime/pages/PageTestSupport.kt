package dev.cem.runtime.pages

import dev.cem.contract.ProfileKey
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.install.installZip
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal const val PAGE_POPUP_HTML =
    "<!doctype html><html><body><script src=\"assets/popup.js\"></script>popup</body></html>"
internal const val PAGE_OPTIONS_HTML =
    "<!doctype html><html><body>options</body></html>"
internal const val PAGE_POPUP_JS = "document.title = 'popup';"

internal val PAGE_TEST_PROFILE = ProfileKey("cem-app-test", incognito = false)

internal fun pageManifest(
    popup: String? = "popup.html",
    optionsUiPage: String? = null,
    openInTab: Boolean? = null,
    optionsPage: String? = null,
    permissions: List<String> = emptyList(),
    version: String = "1.0",
): String = buildString {
    append("""{"manifest_version":3,"name":"Page Fixture","version":""")
    append(jsonString(version))
    if (permissions.isNotEmpty()) {
        append(""","permissions":[""")
        append(permissions.joinToString(",") { jsonString(it) })
        append(']')
    }
    if (popup != null) {
        append(""","action":{"default_popup":""")
        append(jsonString(popup))
        append('}')
    }
    if (optionsUiPage != null) {
        append(""","options_ui":{"page":""")
        append(jsonString(optionsUiPage))
        if (openInTab != null) {
            append(""","open_in_tab":$openInTab""")
        }
        append('}')
    }
    if (optionsPage != null) {
        append(""","options_page":""")
        append(jsonString(optionsPage))
    }
    append('}')
}

private fun jsonString(value: String): String = kotlinx.serialization.json.JsonPrimitive(value).toString()

internal fun pageJson(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

internal class PageFixture : AutoCloseable {
    val root: Path = Files.createTempDirectory("cem-extension-pages-test")
    private val store = InstallationStore(root)

    fun install(
        manifest: String = pageManifest(),
        files: Map<String, ByteArray> = mapOf(
            "popup.html" to PAGE_POPUP_HTML.toByteArray(),
            "options.html" to PAGE_OPTIONS_HTML.toByteArray(),
            "assets/popup.js" to PAGE_POPUP_JS.toByteArray(),
        ),
        enabled: Boolean = true,
    ): InstalledExtension {
        val installed = installZip(store, manifest, files)
        return if (enabled) store.setEnabled(installed.id, true) else installed
    }

    fun update(
        extensionId: String,
        manifest: String,
        files: Map<String, ByteArray>,
    ): InstalledExtension = installZip(store, manifest, files, updateId = extensionId)

    fun lookup(extensionId: String): InstalledExtension? = try {
        store.get(extensionId)
    } catch (_: Exception) {
        null
    }

    fun setEnabled(extensionId: String, enabled: Boolean): InstalledExtension {
        return store.setEnabled(extensionId, enabled)
    }

    fun manager(
        limits: ExtensionPageLimits = ExtensionPageLimits(),
        clock: () -> Long = System::currentTimeMillis,
        policy: ExtensionPageHostPolicy = ExtensionPageHostPolicy.productionStaticPages,
    ): ExtensionPageManager =
        ExtensionPageManager(InstallationPageCatalog(::lookup), limits, clock, policy)

    override fun close() {
        root.toFile().deleteRecursively()
    }
}

internal fun pageRequest(
    extensionId: String,
    kind: ExtensionPageKind = ExtensionPageKind.POPUP,
    profile: ProfileKey = PAGE_TEST_PROFILE,
): ExtensionPageRequest = ExtensionPageRequest(extensionId, kind, profile)

internal fun openAndClaim(
    manager: ExtensionPageManager,
    extensionId: String,
    kind: ExtensionPageKind = ExtensionPageKind.POPUP,
): Pair<ExtensionPageLaunch, ExtensionPageHandle> {
    val open = manager.open(pageRequest(extensionId, kind))
    check(open is ExtensionPageOpenResult.Started) { "open failed: $open" }
    val claim = manager.claim(open.launch.token)
    check(claim is ExtensionPageClaimResult.Claimed) { "claim failed: $claim" }
    return open.launch to claim.handle
}
