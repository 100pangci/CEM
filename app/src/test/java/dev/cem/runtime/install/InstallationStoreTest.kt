package dev.cem.runtime.install

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallationStoreTest {
    @Rule
    @JvmField
    val temporary = TemporaryFolder()

    private fun newRoot(name: String = "root"): Path = temporary.newFolder(name).toPath()

    @Test
    fun installsZipAndExposesSnapshot() {
        val root = newRoot()
        val store = InstallationStore(root)
        val manifest = testManifest("CEM Store Fixture")
        val installed = installZip(
            store = store,
            manifest = manifest,
            files = mapOf(
                "content.js" to TEST_SCRIPT.toByteArray(),
                "nested/dir/asset.txt" to "payload".toByteArray(),
            ),
        )

        assertTrue(installed.identity.extensionId.matches(Regex("[a-p]{32}")))
        assertTrue(installed.identity.installationId.matches(Regex("[0-9a-f]{32}")))
        assertEquals(installed.identity.extensionId, installed.id)
        assertEquals(3, installed.manifest.manifestVersion)
        assertEquals("CEM Store Fixture", installed.manifest.name)
        assertEquals("1.0", installed.manifest.version.text)
        assertFalse("new installs start disabled", installed.enabled)
        assertEquals(1L, installed.generation)
        assertEquals(emptySet<String>(), installed.grantedPermissions)
        assertEquals(TEST_SCRIPT, installed.readText("content.js"))
        assertEquals("payload", installed.readText("nested/dir/asset.txt"))
        assertEquals(manifest, installed.readText("manifest.json"))
        assertEquals(
            "CEM Store Fixture",
            (installed.manifestJson["name"] as JsonPrimitive).content,
        )

        val listed = store.list()
        assertEquals(1, listed.size)
        assertEquals(installed.identity, listed.single().identity)
        assertEquals(installed.generation, listed.single().generation)
    }

    @Test
    fun firstInstallStartsDisabledAndEnableIsExplicit() {
        val store = InstallationStore(newRoot())
        val installed = installZip(store)

        assertFalse(installed.enabled)
        assertEquals(1L, installed.generation)

        val enabled = store.setEnabled(installed.id, true)
        assertTrue(enabled.enabled)
        assertEquals(installed.identity, enabled.identity)
        assertEquals(2L, enabled.generation)

        val unchanged = store.setEnabled(installed.id, true)
        assertTrue(unchanged.enabled)
        assertEquals(2L, unchanged.generation)

        val disabled = store.setEnabled(installed.id, false)
        assertFalse(disabled.enabled)
        assertEquals(3L, disabled.generation)
        assertEquals(installed.identity, disabled.identity)
    }

    @Test
    fun persistsStoragePermissionOnlyWhenDeclaredAndGranted() {
        val store = InstallationStore(newRoot())
        val manifest = testManifest(permissions = listOf("storage"))

        val granted = installZip(
            store = store,
            manifest = manifest,
            granted = setOf("storage"),
        )
        assertEquals(setOf("storage"), granted.manifest.permissions)
        assertEquals(setOf("storage"), granted.grantedPermissions)

        val notGranted = installZip(
            store = store,
            manifest = testManifest("No Grant", permissions = listOf("storage")),
        )
        assertEquals(emptySet<String>(), notGranted.grantedPermissions)
    }

    @Test
    fun rejectsUnsupportedOrUngrantedPermissions() {
        val store = InstallationStore(newRoot())
        val manifest = testManifest(permissions = listOf("storage"))

        assertInstallFailure(InstallFailure.UNSUPPORTED_PERMISSION) {
            installZip(store, manifest, granted = setOf("tabs"))
        }
        assertInstallFailure(InstallFailure.UNGRANTED_PERMISSION) {
            installZip(store, testManifest(), granted = setOf("storage"))
        }
        // The shared parser already rejects declarations outside {storage}.
        assertInstallFailure(
            InstallFailure.MANIFEST_REJECTED,
            InstallFailure.UNSUPPORTED_PERMISSION,
        ) {
            installZip(store, testManifest(permissions = listOf("tabs")))
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun updateRotatesIdentityAndPreservesEnabledState() {
        val store = InstallationStore(newRoot())
        val first = installZip(
            store = store,
            manifest = testManifest("v1", "1.0"),
            files = mapOf("a.js" to "a".toByteArray()),
        )
        val enabled = store.setEnabled(first.id, true)
        assertTrue(enabled.enabled)

        val second = installZip(
            store = store,
            manifest = testManifest("v2", "2.0"),
            files = mapOf("b.js" to "b".toByteArray()),
            updateId = first.id,
        )

        assertEquals(first.identity.extensionId, second.identity.extensionId)
        assertNotEquals(first.identity.installationId, second.identity.installationId)
        assertTrue("update preserves enabled state", second.enabled)
        assertEquals(3L, second.generation)
        assertEquals("v2", second.manifest.name)
        assertEquals("b", second.readText("b.js"))
        assertInstallFailure(InstallFailure.NOT_FOUND) { second.readText("a.js") }

        val listed = store.list().single()
        assertEquals(second.identity, listed.identity)
        assertEquals(3L, listed.generation)
    }

    @Test
    fun updateRequiresStrictlyGreaterNumericVersion() {
        val store = InstallationStore(newRoot())
        val first = installZip(store, testManifest("v2", "2.0"))
        val initialIdentity = first.identity

        assertInstallFailure(InstallFailure.VERSION_NOT_NEWER) {
            installZip(store, testManifest("same", "2.0"), updateId = first.id)
        }
        assertInstallFailure(InstallFailure.VERSION_NOT_NEWER) {
            installZip(store, testManifest("same-padded", "2.0.0"), updateId = first.id)
        }
        assertInstallFailure(InstallFailure.VERSION_NOT_NEWER) {
            installZip(store, testManifest("lower", "1.9.9"), updateId = first.id)
        }
        assertEquals(initialIdentity, store.list().single().identity)

        val updated = installZip(store, testManifest("v201", "2.0.1"), updateId = first.id)
        assertEquals("v201", updated.manifest.name)
        assertEquals(2L, updated.generation)
        assertEquals(initialIdentity.extensionId, updated.identity.extensionId)
    }

    @Test
    fun failedUpdateLeavesPreviousRevisionIntact() {
        val store = InstallationStore(newRoot())
        val first = installZip(
            store = store,
            manifest = testManifest("v1", "1.0"),
            files = mapOf("a.js" to "a".toByteArray()),
        )

        assertInstallFailure(InstallFailure.UNGRANTED_PERMISSION) {
            installZip(
                store = store,
                manifest = testManifest("bad", "2.0"),
                files = mapOf("b.js" to "b".toByteArray()),
                granted = setOf("storage"),
                updateId = first.id,
            )
        }
        assertInstallFailure(InstallFailure.MISSING_MANIFEST) {
            installBytes(
                store = store,
                bytes = zipOf(mapOf("x.js" to "x".toByteArray())),
                updateId = first.id,
            )
        }

        val listed = store.list().single()
        assertEquals(first.identity, listed.identity)
        assertEquals(first.generation, listed.generation)
        assertEquals("a", listed.readText("a.js"))
        assertEquals("v1", listed.manifest.name)
    }

    @Test
    fun updateRequiresTheSameReleaseIdentity() {
        val store = InstallationStore(newRoot())
        val first = installZip(
            store = store,
            manifest = testManifest("keyed", "1.0", key = TestKeys.firstBase64),
            files = mapOf("a.js" to "a".toByteArray()),
        )

        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
            installZip(
                store = store,
                manifest = testManifest("other", "2.0", key = TestKeys.secondBase64),
                updateId = first.id,
            )
        }
        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
            installZip(
                store = store,
                manifest = testManifest("keyless", "2.0"),
                updateId = first.id,
            )
        }

        val updated = installZip(
            store = store,
            manifest = testManifest("same", "2.0", key = TestKeys.firstBase64),
            updateId = first.id,
        )
        assertEquals(first.id, updated.id)
        assertEquals("same", updated.manifest.name)
    }

    @Test
    fun keyDerivesStableExtensionId() {
        val store = InstallationStore(newRoot())
        val first = installZip(
            store = store,
            manifest = testManifest("keyed", key = TestKeys.firstBase64),
        )

        assertEquals(InstallSupport.deriveExtensionId(TestKeys.first.public.encoded), first.id)
        assertInstallFailure(InstallFailure.ALREADY_INSTALLED) {
            installZip(
                store = store,
                manifest = testManifest("keyed again", key = TestKeys.firstBase64),
            )
        }

        val updated = installZip(
            store = store,
            manifest = testManifest("keyed v2", "2.0", key = TestKeys.firstBase64),
            updateId = first.id,
        )
        assertEquals(first.id, updated.id)
    }

    @Test
    fun updateRequiresAnExistingValidTargetId() {
        val store = InstallationStore(newRoot())
        val missing = "a".repeat(32)

        assertInstallFailure(InstallFailure.NOT_FOUND) {
            installZip(store, testManifest("x", "2.0"), updateId = missing)
        }
        assertInstallFailure(InstallFailure.INVALID_ARGUMENT) {
            installZip(store, testManifest(), updateId = "not-an-id")
        }
    }

    @Test
    fun uninstallRemovesInstallationAtomically() {
        val root = newRoot()
        val store = InstallationStore(root)
        val installed = installZip(store)
        val directory = root.resolve("extensions").resolve(installed.id)
        assertTrue(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))

        store.uninstall(installed.id)

        assertFalse(Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
        assertTrue(store.list().isEmpty())
        assertTrue(InstallationStore(root).list().isEmpty())
        assertInstallFailure(InstallFailure.NOT_FOUND) { store.uninstall(installed.id) }
    }

    @Test
    fun uninstallFailsClosedWhenTheAtomicMoveFails() {
        val root = newRoot()
        val store = InstallationStore(root)
        val installed = installZip(store)

        val trash = root.resolve("trash")
        Files.delete(trash)
        Files.write(trash, byteArrayOf(1))

        assertInstallFailure(InstallFailure.IO) { store.uninstall(installed.id) }

        val listed = store.list().single()
        assertEquals(installed.identity, listed.identity)
        assertEquals(TEST_SCRIPT, listed.readText("content.js"))
    }

    @Test
    fun stateSurvivesRestart() {
        val root = newRoot()
        val store = InstallationStore(root)
        val installed = installZip(
            store = store,
            manifest = testManifest(permissions = listOf("storage")),
            granted = setOf("storage"),
        )
        val enabled = store.setEnabled(installed.id, true)

        val reopened = InstallationStore(root)
        val loaded = reopened.list().single()

        assertEquals(enabled.identity, loaded.identity)
        assertEquals(enabled.generation, loaded.generation)
        assertTrue(loaded.enabled)
        assertEquals(setOf("storage"), loaded.grantedPermissions)
        assertEquals(TEST_SCRIPT, loaded.readText("content.js"))
        assertEquals(installed.manifestJson, loaded.manifestJson)
    }

    @Test
    fun startupRemovesIncompleteInstallationDirectories() {
        val root = newRoot()
        InstallationStore(root)
        val incomplete = root.resolve("extensions").resolve("b".repeat(32))
        Files.createDirectory(incomplete)
        Files.write(incomplete.resolve("snapshot-1.snap"), byteArrayOf(1, 2, 3))

        val reopened = InstallationStore(root)
        assertFalse(Files.exists(incomplete, LinkOption.NOFOLLOW_LINKS))
        assertTrue(reopened.list().isEmpty())
    }

    @Test
    fun listSkipsCorruptStateAndCleansOrphans() {
        val root = newRoot()
        val store = InstallationStore(root)
        val good = installZip(store, testManifest("good"))
        val bad = installZip(store, testManifest("bad"))
        val goodDirectory = root.resolve("extensions").resolve(good.id)
        val badDirectory = root.resolve("extensions").resolve(bad.id)

        Files.write(goodDirectory.resolve("snapshot-99.snap"), byteArrayOf(1, 2, 3))
        Files.write(goodDirectory.resolve("state-orphan.tmp"), byteArrayOf(4))
        Files.write(root.resolve("tmp").resolve("snapshot-orphan.tmp"), byteArrayOf(5))
        Files.createDirectory(root.resolve("trash").resolve("orphan"))
        Files.write(badDirectory.resolve("state.json"), "not-json".toByteArray())

        val reopened = InstallationStore(root)
        assertFalse(Files.exists(root.resolve("tmp").resolve("snapshot-orphan.tmp")))
        assertFalse(Files.exists(root.resolve("trash").resolve("orphan")))

        val listed = reopened.list()
        assertEquals(listOf(good.id), listed.map { it.id })
        assertFalse(Files.exists(goodDirectory.resolve("snapshot-99.snap")))
        assertFalse(Files.exists(goodDirectory.resolve("state-orphan.tmp")))
        assertInstallFailure(InstallFailure.CORRUPT_STATE) {
            reopened.setEnabled(bad.id, true)
        }
    }

    @Test
    fun corruptSnapshotIsSkipped() {
        val root = newRoot()
        val store = InstallationStore(root)
        val installed = installZip(store)
        val snapshot = root.resolve("extensions")
            .resolve(installed.id)
            .resolve("snapshot-1.snap")
        val bytes = Files.readAllBytes(snapshot)
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x01).toByte()
        Files.write(snapshot, bytes)

        assertTrue(store.list().isEmpty())
        assertInstallFailure(InstallFailure.CORRUPT_STATE) {
            store.setEnabled(installed.id, true)
        }
    }

    @Test
    fun payloadPathsAreNeverWrittenToDisk() {
        val root = newRoot()
        val store = InstallationStore(root)
        val installed = installZip(
            store = store,
            files = mapOf("nested/dir/file.js" to "x".toByteArray()),
        )

        assertEquals("x", installed.readText("nested/dir/file.js"))

        val paths = mutableListOf<String>()
        Files.walkFileTree(
            root,
            object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attributes: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    paths += root.relativize(file).toString().replace('\\', '/')
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            },
        )
        assertTrue(paths.none { it.contains("nested") })
        assertTrue(paths.none { it.endsWith("file.js") })
        assertTrue(paths.any { it.endsWith("snapshot-1.snap") })
    }

    @Test
    fun doesNotCloseTheCallerInputStream() {
        val zip = zipOf(
            mapOf(
                "manifest.json" to testManifest().toByteArray(),
                "content.js" to TEST_SCRIPT.toByteArray(),
            ),
        )
        val closed = AtomicBoolean(false)
        val input = object : ByteArrayInputStream(zip) {
            override fun close() {
                closed.set(true)
                super.close()
            }
        }

        InstallationStore(newRoot()).installZip(input)

        assertFalse(closed.get())
    }

    @Test
    fun listIsSortedByExtensionId() {
        val store = InstallationStore(newRoot())
        installZip(store, testManifest("one"))
        installZip(store, testManifest("two"))

        val ids = store.list().map { it.id }
        assertEquals(ids.sorted(), ids)
    }
}
