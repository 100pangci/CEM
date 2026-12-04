package dev.cem.tests

import android.app.Activity
import android.app.Instrumentation
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.install.ExtensionDisplayMetadata
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallSource
import dev.cem.runtime.install.InstallSupport
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.crx.ChromeWebStore
import dev.cem.runtime.install.crx.Crx3Verifier
import dev.cem.runtime.install.nativebridge.ExtensionIdNative
import dev.cem.runtime.storage.LocalStorage
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Explicit test APK entry; never reads a user's installation registry or launches Chrome. */
class InstallationSmoke : Instrumentation() {
    private var fetchPublic = false
    private var auditStoreTargets = false
    private var compareNetwork = false
    private var verifyPages = false
    private var publicCrxBase64: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        fetchPublic = arguments?.getString("fetchPublic") == "true"
        auditStoreTargets = arguments?.getString("auditStoreTargets") == "true"
        compareNetwork = arguments?.getString("compareNetwork") == "true"
        verifyPages = arguments?.getString("verifyPages") == "true"
        publicCrxBase64 = arguments?.getString("publicCrxBase64")
        start()
    }

    override fun onStart() {
        val log = StringBuilder()
        var result = Activity.RESULT_CANCELED
        try {
            val input = "abc".toByteArray()
            val id = InstallSupport.deriveExtensionId(input)
            check(ExtensionIdNative.isAvailable && ExtensionIdNative.deriveExtensionId(input) == id)
            check(ExtensionIdNative.isValidExtensionId(id) == true)
            log.appendLine("nativeCrxIdSelfTest=PASSED")
            checkLocalInstall()
            log.appendLine("localSignedCrxPreviewCommitReloadTamper=PASSED")
            log.appendLine("localSignedCrxLocalizedDisplay=PASSED")
            log.appendLine("installationBackupRestoreAndAuthorityDowngrade=PASSED")
            WorkerSmoke.run(targetContext.cacheDir.toPath())
            log.appendLine("quickJsRuntimeSnapshotModuleAndEvent=PASSED")
            WorkerSmoke.runIsolatedProcess(targetContext)
            log.appendLine("isolatedProcessQuickJsModuleAndEvent=PASSED")
            if (verifyPages) {
                ExtensionPageSmoke.run(this)
                log.appendLine("webViewFixturePopupOptionsHtmlCssAndJavaScript=PASSED")
            }
            if (compareNetwork) compareAppNetwork(log)
            if (auditStoreTargets) auditStoreTargets(log)
            if (fetchPublic) checkPublicOffer(log)
            publicCrxBase64?.let { encoded ->
                check(encoded.length in 1..8192)
                val archive = Base64.getDecoder().decode(encoded)
                val release = archive.inputStream().use(::installPublicSample)
                log.appendLine("externallyDownloadedStoreCrxDeviceProofAndPrivateSnapshot=PASSED:$release")
            }
            log.appendLine("installationSmoke=PASSED")
            result = Activity.RESULT_OK
        } catch (e: Exception) {
            log.appendLine("installationSmoke=FAILED:${e.javaClass.simpleName}:${(e as? InstallException)?.failure ?: ""}")
            log.appendLine(e.stackTraceToString().lineSequence().take(24).joinToString("\n"))
        } catch (e: LinkageError) {
            log.appendLine("installationSmoke=FAILED:${e.javaClass.simpleName}")
        } finally {
            finish(result, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, log.toString()) })
        }
    }

    private fun checkLocalInstall() {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "cem-smoke-")
        try {
            val store = InstallationStore(root)
            val (id, archive) = fixture()
            val preview = store.prepareLocal(archive.inputStream(), isDirectory = false)
            check(preview.extensionId == id && store.list().isEmpty())
            val installed = store.installPrepared(preview, setOf("storage"), null)
            check(installed.source == InstallSource.SIGNED_CRX && !installed.enabled)
            val reloaded = InstallationStore(root).get(id)
            check(reloaded.verifiedRelease == installed.verifiedRelease)
            check(reloaded.manifestJson == preview.compatibility.rawManifest && reloaded.manifest.name == "__MSG_name__")
            val display = ExtensionDisplayMetadata.resolve(reloaded.manifestJson, reloaded.resources, Locale.ENGLISH)
            check(display.name == "CEM device smoke")
            archive[archive.lastIndex] = (archive.last().toInt() xor 1).toByte()
            check(runCatching { store.prepareCrx(archive.inputStream()) }.exceptionOrNull() is InstallException)
            check(store.get(id).identity == installed.identity)

            store.setEnabled(id, true)
            val bytes = ByteArrayOutputStream().also(store::backupTo).toByteArray()
            val restoreRoot = Files.createTempDirectory(targetContext.cacheDir.toPath(), "cem-restore-smoke-")
            try {
                val destination = InstallationStore(restoreRoot)
                val damagedBackup = bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
                check(runCatching { destination.restoreFrom(damagedBackup.inputStream()) }.exceptionOrNull() is InstallException)
                check(destination.list().isEmpty())
                val restored = destination.restoreFrom(bytes.inputStream()).single()
                val afterReopen = InstallationStore(restoreRoot).get(id)
                check(restored.identity == installed.identity && afterReopen.identity == installed.identity)
                check(afterReopen.manifestJson == installed.manifestJson)
                check(!afterReopen.enabled && afterReopen.grantedPermissions.isEmpty())
                check(afterReopen.source == InstallSource.ZIP && afterReopen.verifiedRelease == null)
                check(runCatching { destination.restoreFrom(bytes.inputStream()) }.exceptionOrNull() is InstallException)
            } finally {
                check(restoreRoot.toFile().deleteRecursively())
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    @Suppress("DEPRECATION")
    private fun compareAppNetwork(log: StringBuilder) {
        val manager = checkNotNull(targetContext.getSystemService(ConnectivityManager::class.java))
        val network = manager.activeNetwork
        val caps = manager.getNetworkCapabilities(network)
        val link = manager.getLinkProperties(network)
        log.appendLine("activeNetworkAvailable=${network != null}")
        log.appendLine("activeNetworkVpn=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true}")
        log.appendLine("activeNetworkValidated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true}")
        log.appendLine("activeNetworkHasProxy=${link?.httpProxy != null}")
        log.appendLine("processBoundToNetwork=${manager.boundNetworkForProcess != null}")

        fun probe(name: String, run: () -> String) {
            val value = try { run() } catch (error: Exception) {
                (error as? InstallException)?.failure?.name ?: error.javaClass.simpleName
            }
            log.appendLine("$name=$value")
        }
        val host = "clients2.google.com"
        val chromeVersion = targetContext.packageManager.getPackageInfo("com.android.chrome", 0).versionName
        val defaultProxy = manager.defaultProxy
        log.appendLine("systemDefaultHasProxy=${defaultProxy != null}")
        log.appendLine("javaSelectsProxy=${ProxySelector.getDefault()?.select(URI("https://$host/"))?.firstOrNull()?.type() == Proxy.Type.HTTP}")
        probe("publicControlDefaultDns") { InetAddress.getAllByName("example.com"); "OK" }
        probe("storeDefaultDns") { InetAddress.getAllByName(host); "OK" }
        if (network != null && network == manager.activeNetwork) {
            probe("storeActiveNetworkPackage") {
                ChromeWebStore.openPackage(PUBLIC_SAMPLE, chromeVersion = chromeVersion, connection = {
                    network.openConnection(it) as javax.net.ssl.HttpsURLConnection
                }).use(::installPublicSample)
            }
            val proxy = defaultProxy ?: link?.httpProxy
            val proxyHost = proxy?.host?.takeIf { it == "localhost" || it == "127.0.0.1" || it == "::1" }
            if (proxy != null && proxyHost != null && proxy.port in 1..65535 && proxy.pacFileUrl == Uri.EMPTY &&
                proxy.exclusionList.none { it.isNotBlank() } && network == manager.activeNetwork
            ) {
                val endpoint = InetSocketAddress(proxyHost, proxy.port)
                probe("configuredProxyTcpFromApp") {
                    Socket().use { it.connect(endpoint, 4_000) }
                    "OK"
                }
                probe("storeConfiguredProxyPackage") {
                    val route = Proxy(Proxy.Type.HTTP, endpoint)
                    ChromeWebStore.openPackage(PUBLIC_SAMPLE, chromeVersion = chromeVersion, connection = {
                        it.openConnection(route) as javax.net.ssl.HttpsURLConnection
                    }).use(::installPublicSample)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun checkPublicOffer(log: StringBuilder) {
        // This fixed public sample may change or disappear; live networking is never a CI requirement.
        val chromeVersion = targetContext.packageManager.getPackageInfo("com.android.chrome", 0).versionName
        val release = ChromeWebStore.openPackage(PUBLIC_SAMPLE, chromeVersion = chromeVersion).use(::installPublicSample)
        log.appendLine("publicStoreDownloadPublisherProofAndPrivateSnapshot=PASSED:$release")
        val noUpdate = runCatching {
            ChromeWebStore.openPackage(PUBLIC_SAMPLE, release, chromeVersion).use { }
        }.exceptionOrNull()
        if (noUpdate !is InstallException || noUpdate.failure != InstallFailure.STORE_NO_UPDATE) {
            throw noUpdate ?: IllegalStateException("same-version request unexpectedly offered a package")
        }
        log.appendLine("sameVersionStoreCheck=STORE_NO_UPDATE")
    }

    @Suppress("DEPRECATION")
    private fun auditStoreTargets(log: StringBuilder) {
        check(targetContext.packageName == "dev.cem.probe.smoke")
        val chromeVersion = targetContext.packageManager.getPackageInfo("com.android.chrome", 0).versionName
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "cem-target-audit-")
        try {
            val store = InstallationStore(root)
            val completed = STORE_TARGETS.map { (name, id) ->
                try {
                    val preview = ChromeWebStore.openPackage(id, chromeVersion = chromeVersion).use { store.prepareCrx(it, id) }
                    check(preview.extensionId == id && preview.source == InstallSource.CHROME_WEB_STORE)
                    log.appendLine("${name}StorePreview=READY:${preview.manifest.version.text}")
                    true
                } catch (error: InstallException) {
                    // These happen only after the official offer, payload and CRX proofs were checked.
                    val postProof = error.failure == InstallFailure.LIMIT_EXCEEDED || error.failure == InstallFailure.MANIFEST_REJECTED
                    val status = if (postProof) "REJECTED" else "FAILED"
                    val issues = error.manifestIssues.map { it.code.name }.distinct().joinToString(",")
                    log.appendLine("${name}StorePreview=$status:${error.failure.name}${if (issues.isEmpty()) "" else ":$issues"}")
                    postProof
                }
            }
            check(store.list().isEmpty())
            check(completed.all { it }) { "Could not finish both store preview audits" }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun installPublicSample(input: java.io.InputStream): String {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "cem-store-smoke-")
        try {
            val registry = Files.createDirectory(root.resolve("registry"))
            val store = InstallationStore(registry)
            val storage = LocalStorage(Files.createDirectory(root.resolve("storage")))
            val prepared = store.prepareCrx(input, PUBLIC_SAMPLE)
            check(prepared.extensionId == PUBLIC_SAMPLE && prepared.source == InstallSource.CHROME_WEB_STORE && store.list().isEmpty())
            ExtensionRuntime(store, storage, verifiedTimings = emptySet()).use { runtime ->
                val installed = runtime.installPrepared(prepared, emptySet(), null)
                check(installed.verifiedRelease?.publisherKeySha256 == Crx3Verifier.STORE_PUBLISHER_SHA256)
                check(!installed.enabled && InstallationStore(registry).get(PUBLIC_SAMPLE).id == PUBLIC_SAMPLE)
                check(runtime.setEnabled(PUBLIC_SAMPLE, true).enabled)
                check(runtime.setEnabled(PUBLIC_SAMPLE, false).enabled.not())
                return installed.manifest.version.text
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun fixture(): Pair<String, ByteArray> {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val public = key.public.encoded
        val signed = field(1, MessageDigest.getInstance("SHA-256").digest(public).copyOf(16))
        val payload = ByteArrayOutputStream().also { raw ->
            ZipOutputStream(raw).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write("""{"manifest_version":3,"name":"__MSG_name__","default_locale":"en","version":"1.0","permissions":["storage"]}""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("_locales/en/messages.json"))
                zip.write("""{"name":{"message":"CEM device smoke"}}""".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(key.private)
            update("CRX3 SignedData\u0000".toByteArray())
            update(le32(signed.size))
            update(signed)
            update(payload)
            sign()
        }
        val header = field(2, field(1, public) + field(2, sig)) + field(10000, signed)
        return InstallSupport.deriveExtensionId(public) to ("Cr24".toByteArray() + le32(3) + le32(header.size) + header + payload)
    }

    private fun field(id: Int, data: ByteArray) = varint(id * 8 + 2) + varint(data.size) + data
    private fun varint(n: Int): ByteArray = if (n < 128) byteArrayOf(n.toByte())
        else byteArrayOf((n or 128).toByte()) + varint(n ushr 7)
    private fun le32(n: Int) = ByteArray(4) { (n ushr (it * 8)).toByte() }

    private companion object {
        const val PUBLIC_SAMPLE = "eilepfdjekonjieemdodnokalhncdkfi"
        val STORE_TARGETS = listOf(
            "adGuard" to "bgnkhhnnamicmpeenaelnjfhikgbkllg",
            "tampermonkey" to "dhdgffkkebhmkfjojejmpbldmpobfkfo",
        )
    }
}
