package dev.cem.runtime.install.crx

import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.InstallFailure
import dev.cem.runtime.install.InstallSource
import dev.cem.runtime.install.InstallSupport
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.install.InstalledExtension
import dev.cem.runtime.install.TEST_SCRIPT
import dev.cem.runtime.install.TestKeys
import dev.cem.runtime.install.VerifiedRelease
import dev.cem.runtime.install.assertInstallFailure
import dev.cem.runtime.install.testManifest
import dev.cem.runtime.install.zipOf
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StoragePartition
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Offline orchestration tests for the official store update path.
 *
 * The download and CRX preparation seams are injected so each scenario can
 * exercise source/identity/version, permission-diff, approval, stale-preview
 * and atomic-failure behavior without network access or a Google signing key.
 * Real CRX3 proof verification stays in [OfficialCrxInstallTest] and
 * [SignedInstallationStoreTest]; this class never executes extension code.
 */
class StoreUpdateServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun checkPreviewsWithoutCommittingAndDiscardReleasesTheSnapshot() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0", permissions = listOf("storage"), grants = setOf("storage"))
        val downloads = mutableListOf<String>()
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0", permissions = listOf("storage"))),
            downloads = downloads,
        )

        val update = requireNotNull(service.check(installed))

        assertEquals(installed.id, update.extensionId)
        assertEquals("1.0", update.fromVersion)
        assertEquals("2.0", update.toVersion)
        assertEquals(setOf("storage"), update.permissions.retainedGrants)
        assertEquals(emptySet<String>(), update.permissions.newPermissions)
        assertFalse(update.requiresPermissionApproval)
        assertEquals(setOf("storage"), update.automaticGrants)
        assertEquals(listOf("${installed.id}|1.0|158.0.8127.42"), downloads)
        // The preview is staged only; the active revision is untouched.
        assertEquals("1.0", store.get(installed.id).manifest.version.text)
        assertFalse(stagedFiles(root).isEmpty())

        update.discard()

        assertEquals("1.0", store.get(installed.id).manifest.version.text)
        assertTrue(stagedFiles(root).isEmpty())
    }

    @Test fun newExecutablePermissionNeedsExplicitApprovalAndIsNotGrantedByDefault() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0", permissions = listOf("storage"))),
        )

        val update = requireNotNull(service.check(installed))

        assertEquals(setOf("storage"), update.permissions.newPermissions)
        assertTrue(update.requiresPermissionApproval)
        assertEquals(emptySet<String>(), update.automaticGrants)

        val committed = service.commit(update)

        assertEquals("2.0", committed.manifest.version.text)
        assertEquals(emptySet<String>(), committed.grantedPermissions)
        assertEquals("2.0", store.get(installed.id).manifest.version.text)
        assertTrue(stagedFiles(root).isEmpty())
    }

    @Test fun explicitlyApprovedNewExecutablePermissionIsPersisted() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0", permissions = listOf("storage"))),
        )
        val update = requireNotNull(service.check(installed))

        val committed = service.commit(update, setOf("storage"))

        assertEquals(setOf("storage"), committed.grantedPermissions)
        assertEquals(setOf("storage"), InstallationStore(root).get(installed.id).grantedPermissions)
    }

    @Test fun optionalHostAndUnexecutableDeclarationsForceReviewButNeverBecomeGrants() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val service = service(
            store,
            prepared = preparedFor(
                store,
                updateManifest(
                    "2.0",
                    permissions = listOf("tabs"),
                    optionalPermissions = listOf("downloads"),
                    hostPermissions = listOf("https://*.example.com/*"),
                    optionalHostPermissions = listOf("https://optional.example/*"),
                    matches = listOf("http://localhost/*", "https://*.example.com/*"),
                ),
            ),
        )

        val update = requireNotNull(service.check(installed))

        assertTrue(update.requiresPermissionApproval)
        assertTrue(update.permissions.newPermissions.contains("tabs"))
        assertTrue(update.permissions.newOptionalPermissions.contains("downloads"))
        assertTrue(update.permissions.newHostPermissions.contains("https://*.example.com/*"))
        assertTrue(update.permissions.newOptionalHostPermissions.contains("https://optional.example/*"))
        assertTrue(update.permissions.newScriptHosts.contains("https://*.example.com/*"))
        assertTrue(update.permissions.newDeclarations.contains("permission:tabs"))
        assertTrue(update.permissions.newDeclarations.contains("optional_permission:downloads"))
        assertTrue(update.permissions.newDeclarations.contains("host_permission:https://*.example.com/*"))
        assertTrue(update.permissions.newDeclarations.contains("content_script_host:https://*.example.com/*"))
        assertEquals(emptySet<String>(), update.automaticGrants)
        // A non-executable declaration can never be approved as a grant.
        assertInstallFailure(InstallFailure.UNGRANTED_PERMISSION) {
            service.commit(update, setOf("tabs"))
        }
        assertEquals("1.0", store.get(installed.id).manifest.version.text)
    }

    @Test fun unsupportedDeclarationsCanBeInstalledOnlyWithNoNewGrants() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val service = service(
            store,
            prepared = preparedFor(
                store,
                updateManifest(
                    "2.0",
                    permissions = listOf("tabs"),
                    optionalPermissions = listOf("downloads"),
                    hostPermissions = listOf("https://*.example.com/*"),
                ),
            ),
        )
        val update = requireNotNull(service.check(installed))

        val committed = service.commit(update)

        assertEquals(emptySet<String>(), committed.grantedPermissions)
        assertEquals("2.0", store.get(installed.id).manifest.version.text)
    }

    @Test fun downgradeAndSameVersionAreRejectedAgainstInstalledState() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "2.0", permissions = listOf("storage"))

        for (version in listOf("2.0", "1.9")) {
            val service = service(
                store,
                prepared = preparedFor(store, updateManifest(version, permissions = listOf("storage"))),
            )
            assertInstallFailure(InstallFailure.VERSION_NOT_NEWER) { service.check(installed) }
            assertTrue(stagedFiles(root).isEmpty())
            assertEquals("2.0", store.get(installed.id).manifest.version.text)
        }
    }

    @Test fun differentDeveloperFingerprintOrExtensionIdentityIsRejected() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val differentDeveloper = preparedFor(
            store,
            updateManifest("2.0"),
            signer = TestKeys.second,
            id = installed.id,
        )
        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
            service(store, prepared = differentDeveloper).check(installed)
        }

        val differentId = preparedFor(
            store,
            updateManifest("2.0"),
            signer = TestKeys.second,
        )
        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
            service(store, prepared = differentId).check(installed)
        }
        assertEquals("1.0", store.get(installed.id).manifest.version.text)
    }

    @Test fun nonStoreInstallationsNeverReachTheStore() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installZip(store, manifest = testManifest(version = "1.0"))
        val downloads = mutableListOf<String>()
        val unused = preparedFor(store, updateManifest("2.0"))
        val service = service(
            store,
            prepared = unused,
            downloads = downloads,
        )

        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) { service.check(installed) }

        assertTrue(downloads.isEmpty())
        unused.discard()
    }

    @Test fun noUpdateReturnsNullAfterOneOfficialRequest() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val downloads = mutableListOf<String>()
        val unused = preparedFor(store, updateManifest("2.0"))
        val service = service(
            store,
            prepared = unused,
            downloads = downloads,
            noUpdate = true,
        )

        assertNull(service.check(installed))
        assertEquals(listOf("${installed.id}|1.0|158.0.8127.42"), downloads)
        assertEquals("1.0", store.get(installed.id).manifest.version.text)
        unused.discard()
        assertTrue(stagedFiles(root).isEmpty())
    }

    @Test fun stalePreviewIsRejectedAndOldRevisionSurvives() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0")
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0")),
        )
        val update = requireNotNull(service.check(installed))
        // A state change (for example enabling the extension) rotates generation.
        store.setEnabled(installed.id, true)

        assertInstallFailure(InstallFailure.UPDATE_TARGET_CHANGED) { service.commit(update) }

        val current = store.get(installed.id)
        assertEquals("1.0", current.manifest.version.text)
        assertTrue(current.enabled)
        assertTrue(stagedFiles(root).isEmpty())
    }

    @Test fun failedPlatformInstallKeepsThePreviousRevisionAndDiscardsThePreview() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0", permissions = listOf("storage"), grants = setOf("storage"))
        var called = false
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0", permissions = listOf("storage"))),
            install = { _, _, _ ->
                called = true
                throw InstallException(InstallFailure.IO, "platform install failed")
            },
        )
        val update = requireNotNull(service.check(installed))

        assertInstallFailure(InstallFailure.IO) { service.commit(update) }

        assertTrue(called)
        val current = store.get(installed.id)
        assertEquals("1.0", current.manifest.version.text)
        assertEquals(setOf("storage"), current.grantedPermissions)
        assertTrue(stagedFiles(root).isEmpty())
    }

    @Test fun updatePreservesLocalStorageAndRotatesInstallationIdentity() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0", permissions = listOf("storage"), grants = setOf("storage"))
        store.setEnabled(installed.id, true)
        val enabled = store.get(installed.id)
        val storage = LocalStorage(temporary.newFolder().toPath())
        val partition = StoragePartition(UUID.randomUUID(), installed.id)
        val data = JsonObject(mapOf("keep" to kotlinx.serialization.json.JsonPrimitive(true)))
        storage.set(partition, data)
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0", permissions = listOf("storage"))),
        )

        val update = requireNotNull(service.check(enabled))
        val committed = service.commit(update)

        assertEquals(data, storage.get(partition))
        assertNotEquals(enabled.identity.installationId, committed.identity.installationId)
        assertNotEquals(enabled.identity, committed.identity)
        assertEquals(enabled.generation + 1, committed.generation)
        assertTrue(committed.enabled)
        assertEquals(setOf("storage"), committed.grantedPermissions)
        assertEquals("2.0", InstallationStore(root).get(installed.id).manifest.version.text)
    }

    @Test fun droppedPermissionIsRevokedButOtherGrantsRemain() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val installed = installStoreExtension(store, root, version = "1.0", permissions = listOf("storage"), grants = setOf("storage"))
        val service = service(
            store,
            prepared = preparedFor(store, updateManifest("2.0")),
        )

        val update = requireNotNull(service.check(installed))

        assertEquals(setOf("storage"), update.permissions.revokedGrants)
        assertEquals(emptySet<String>(), update.permissions.retainedGrants)
        val committed = service.commit(update)
        assertEquals(emptySet<String>(), committed.grantedPermissions)
    }

    private fun installZip(
        store: InstallationStore,
        manifest: String,
    ): InstalledExtension = store.installPrepared(
        store.prepareZip(
            ByteArrayInputStream(
                zipOf(
                    mapOf(
                        "manifest.json" to manifest.toByteArray(),
                        "content.js" to TEST_SCRIPT.toByteArray(),
                    ),
                ),
            ),
        ),
        emptySet(),
        null,
    )

    private fun installStoreExtension(
        store: InstallationStore,
        root: Path,
        version: String,
        permissions: List<String> = emptyList(),
        grants: Set<String> = emptySet(),
    ): InstalledExtension {
        val manifest = updateManifest(version, permissions = permissions)
        val installed = store.installPrepared(
            store.prepareZip(
                ByteArrayInputStream(
                    zipOf(
                        mapOf(
                            "manifest.json" to manifest.toByteArray(),
                            "content.js" to TEST_SCRIPT.toByteArray(),
                        ),
                    ),
                ),
            ),
            grants,
            null,
        )
        promoteToStore(root, installed.id)
        return store.get(installed.id)
    }

    private fun preparedFor(
        store: InstallationStore,
        manifest: String,
        signer: KeyPair = TestKeys.first,
        id: String = InstallSupport.deriveExtensionId(signer.public.encoded),
    ): InstallationStore.Prepared {
        val zip = store.prepareZip(
            ByteArrayInputStream(
                zipOf(
                    mapOf(
                        "manifest.json" to manifest.toByteArray(),
                        "content.js" to TEST_SCRIPT.toByteArray(),
                    ),
                ),
            ),
        )
        return InstallationStore.Prepared(
            store,
            zip.staged,
            zip.resources,
            zip.parsed,
            InstallSource.CHROME_WEB_STORE,
            InstallationStore.SignedIdentity(
                extensionId = id,
                developerKeySha256 = requireNotNull(InstallSupport.fingerprint(signer.public.encoded)),
                release = VerifiedRelease(
                    packageSha256 = "b".repeat(64),
                    publisherKeySha256 = Crx3Verifier.STORE_PUBLISHER_SHA256,
                ),
            ),
        )
    }

    private fun service(
        store: InstallationStore,
        prepared: InstallationStore.Prepared,
        downloads: MutableList<String> = mutableListOf(),
        noUpdate: Boolean = false,
        install: (InstallationStore.Prepared, Set<String>, String) -> InstalledExtension =
            { prepared, grants, id -> store.installPrepared(prepared, grants, id) },
    ): StoreUpdateService = StoreUpdateService(
        store = store,
        install = install,
        chromeVersion = { CHROME_VERSION },
        openPackage = { id, installedVersion, chromeVersion ->
            downloads += "$id|$installedVersion|$chromeVersion"
            if (noUpdate) throw InstallException(InstallFailure.STORE_NO_UPDATE, "no update")
            ByteArrayInputStream(byteArrayOf(1, 2, 3))
        },
        prepare = { _: InputStream, _: String -> prepared },
    )

    /**
     * Rewrites a test installation's schema-2 state so the registry exposes it
     * as an official store install. The snapshot and its key stay a local test
     * fixture; no store publisher signature is forged or checked here.
     */
    private fun promoteToStore(root: Path, id: String) {
        val state = root.resolve("extensions/$id/state.json")
        val original = Json.parseToJsonElement(state.toFile().readText()) as JsonObject
        val promoted = buildJsonObject {
            for ((name, value) in original) {
                if (name != "source" && name != "packageSha256" && name != "publisherKeySha256") {
                    put(name, value)
                }
            }
            put("source", InstallSource.CHROME_WEB_STORE.name)
            put("packageSha256", "a".repeat(64))
            put("publisherKeySha256", Crx3Verifier.STORE_PUBLISHER_SHA256)
        }
        state.toFile().writeText(promoted.toString())
    }

    private fun stagedFiles(root: Path): List<Path> =
        Files.newDirectoryStream(root.resolve("tmp")).use { entries -> entries.toList() }

    private fun updateManifest(
        version: String,
        permissions: List<String> = emptyList(),
        optionalPermissions: List<String> = emptyList(),
        hostPermissions: List<String> = emptyList(),
        optionalHostPermissions: List<String> = emptyList(),
        matches: List<String> = listOf("http://localhost/*"),
        excludeMatches: List<String> = emptyList(),
    ): String = buildString {
        append("""{"manifest_version":3,"name":"Store Update Fixture","version":""")
        append(jsonString(version))
        if (permissions.isNotEmpty()) {
            append(""","permissions":""").append(jsonArray(permissions))
        }
        if (optionalPermissions.isNotEmpty()) {
            append(""","optional_permissions":""").append(jsonArray(optionalPermissions))
        }
        if (hostPermissions.isNotEmpty()) {
            append(""","host_permissions":""").append(jsonArray(hostPermissions))
        }
        if (optionalHostPermissions.isNotEmpty()) {
            append(""","optional_host_permissions":""").append(jsonArray(optionalHostPermissions))
        }
        append(""","content_scripts":[{"matches":""").append(jsonArray(matches))
        if (excludeMatches.isNotEmpty()) {
            append(""","exclude_matches":""").append(jsonArray(excludeMatches))
        }
        append(""","js":["content.js"],"run_at":"document_start","world":"ISOLATED","all_frames":true}]""")
        append(""","key":""").append(jsonString(TestKeys.firstBase64))
        append('}')
    }

    private fun jsonArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]") { jsonString(it) }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (character in value) {
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }

    private fun InstalledExtension.installationIdOrNull(): String = identity.installationId

    private companion object {
        const val CHROME_VERSION = "158.0.8127.42"
    }
}
