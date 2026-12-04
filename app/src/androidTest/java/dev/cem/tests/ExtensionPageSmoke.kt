package dev.cem.tests

import android.app.Instrumentation
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import dev.cem.contract.ProfileKey
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.pages.ExtensionPageHost
import dev.cem.runtime.pages.ExtensionPageHostPolicy
import dev.cem.runtime.pages.ExtensionPageKind
import dev.cem.runtime.pages.ExtensionPageOpenResult
import dev.cem.runtime.pages.ExtensionPageRequest
import dev.cem.runtime.pages.android.ExtensionPageActivity
import dev.cem.runtime.pages.extensionPageManager
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Instrumented WebView, with an explicit allowlist for one local fixture only. */
internal object ExtensionPageSmoke {
    fun run(test: Instrumentation) {
        val context = test.targetContext
        check(ExtensionPageHost.manager() == null) { "Run the page fixture in a fresh instrumentation process" }
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "cem-page-smoke-")
        try {
            val store = InstallationStore(root)
            val id = store.installZip(fixture().inputStream()).id
            store.setEnabled(id, true)
            val pages = extensionPageManager(lookup = store::get, policy = ExtensionPageHostPolicy.fixtures(id))
            ExtensionPageHost.install(pages)
            try {
                for (kind in ExtensionPageKind.entries) {
                    val result = pages.open(ExtensionPageRequest(id, kind, ProfileKey("device-fixture")))
                    check(result is ExtensionPageOpenResult.Started) { "Fixture page was denied: $result" }
                    val activity = test.startActivitySync(ExtensionPageActivity.createIntent(context, result.launch.token)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    try {
                        val values = LinkedBlockingQueue<String>()
                        var rendered = false
                        repeat(16) {
                            if (!rendered) {
                                test.runOnMainSync {
                                    val view = findWebView(activity.window.decorView)
                                    if (view == null) values.add("NO_WEBVIEW") else view.evaluateJavascript(
                                        "document.querySelector('#fixture')?.textContent === 'rendered-${kind.wireName}' && " +
                                            "getComputedStyle(document.querySelector('#fixture')).color === 'rgb(7, 8, 9)' && " +
                                            "typeof globalThis.chrome?.storage === 'undefined'",
                                    ) { values.add(it) }
                                }
                                rendered = values.poll(2, TimeUnit.SECONDS) == "true"
                                if (!rendered) Thread.sleep(150)
                            }
                        }
                        check(rendered) { "Fixture ${kind.wireName} did not render its original HTML, CSS and JS" }
                        if (kind == ExtensionPageKind.POPUP) {
                            // The manager owner revokes a page as soon as its installation is
                            // disabled or its generation changes. The Android host must destroy
                            // already-running page JavaScript, not merely block the next request.
                            store.setEnabled(id, false)
                            check(pages.revokeExtension(id) == 1)
                            test.waitForIdleSync()
                            var webViewDetached = false
                            test.runOnMainSync {
                                webViewDetached = findWebView(activity.window.decorView) == null
                            }
                            check(webViewDetached) { "Revoked popup WebView remained attached" }
                        }
                    } finally {
                        test.runOnMainSync(activity::finish)
                        test.waitForIdleSync()
                    }
                    if (kind == ExtensionPageKind.POPUP) {
                        // Re-enabling creates a new generation; the following options page must
                        // start from that current installation rather than reuse the popup session.
                        store.setEnabled(id, true)
                    }
                }

                // Exercise the same installed popup through the production policy. It must load in
                // static mode, retain its extension-specific origin, and be destroyed on revocation.
                val staticPages = extensionPageManager(
                    lookup = store::get,
                    policy = ExtensionPageHostPolicy.productionStaticPages,
                )
                ExtensionPageHost.install(staticPages)
                val staticResult = staticPages.open(
                    ExtensionPageRequest(id, ExtensionPageKind.POPUP, ProfileKey("device-fixture")),
                ) as? ExtensionPageOpenResult.Started
                    ?: error("Production static page was denied")
                val staticActivity = test.startActivitySync(ExtensionPageActivity.createIntent(context, staticResult.launch.token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                try {
                    var loadedStaticPage = false
                    repeat(16) {
                        if (!loadedStaticPage) {
                            test.runOnMainSync {
                                val view = findWebView(staticActivity.window.decorView)
                                loadedStaticPage = view != null &&
                                    !view.settings.javaScriptEnabled &&
                                    view.url == staticResult.launch.startUrl &&
                                    view.title == "CEM page fixture" &&
                                    view.progress == 100
                            }
                            if (!loadedStaticPage) Thread.sleep(150)
                        }
                    }
                    check(loadedStaticPage) { "Production page did not load with JavaScript disabled" }
                    check(staticPages.revokeExtension(id) == 1)
                    test.waitForIdleSync()
                    var webViewDetached = false
                    test.runOnMainSync {
                        webViewDetached = findWebView(staticActivity.window.decorView) == null
                    }
                    check(webViewDetached) { "Revoked production WebView remained attached" }
                } finally {
                    test.runOnMainSync(staticActivity::finish)
                    test.waitForIdleSync()
                }
            } finally {
                ExtensionPageHost.uninstall()
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
        else -> null
    }

    private fun fixture(): ByteArray = ByteArrayOutputStream().also { result ->
        ZipOutputStream(result).use { zip ->
            val html = """<!doctype html><title>CEM page fixture</title><link rel="stylesheet" href="fixture.css"><p id="fixture">waiting</p><script src="fixture.js"></script>"""
            mapOf(
                "manifest.json" to """{"name":"CEM page fixture","version":"1","manifest_version":3,"action":{"default_popup":"popup.html"},"options_ui":{"page":"options.html","open_in_tab":true}}""",
                "popup.html" to html,
                "options.html" to html,
                "fixture.css" to "#fixture { color: rgb(7, 8, 9); }",
                "fixture.js" to "document.querySelector('#fixture').textContent = 'rendered-' + location.pathname.split('/').at(-1).split('.')[0];",
            ).forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
