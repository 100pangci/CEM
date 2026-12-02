package dev.cem.runtime.install

import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.storage.StoragePartition
import java.io.FilterInputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Signature
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SignedInstallationStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun localCrxIdentityAndProvenanceSurviveReloadAndAnAtomicUpdate() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val id = InstallSupport.deriveExtensionId(TestKeys.first.public.encoded)
        val archive = signedZip(releaseZip("1.0"))
        val draft = store.prepareLocal(archive.inputStream(), isDirectory = false)
        assertEquals(id, draft.extensionId)
        assertTrue(store.list().isEmpty()) // preview must not commit
        val installed = store.installPrepared(draft, setOf("storage"), null)
        assertFalse(installed.enabled)
        assertEquals(InstallSource.SIGNED_CRX, installed.source)
        assertNotNull(installed.verifiedRelease?.packageSha256)
        assertNull(installed.verifiedRelease?.publisherKeySha256)
        val enabled = store.setEnabled(id, true)

        val storage = LocalStorage(temporary.newFolder().toPath())
        val partition = StoragePartition(UUID.randomUUID(), id)
        val data = JsonObject(mapOf("keep" to JsonPrimitive(true)))
        storage.set(partition, data)
        val second = store.prepareCrx(signedZip(releaseZip("2.0")).inputStream())
        store.checkPreparedUpdate(second, enabled)
        val updated = store.installPrepared(second, enabled.grantedPermissions, id)
        assertNotEquals(enabled.identity, updated.identity)
        assertNotEquals(installed.verifiedRelease, updated.verifiedRelease)
        assertEquals(enabled.generation + 1, updated.generation)
        assertTrue(updated.enabled)
        assertEquals(data, storage.get(partition))
        val restored = InstallationStore(root).get(id)
        assertEquals(updated.verifiedRelease, restored.verifiedRelease)
        assertEquals(InstallSource.SIGNED_CRX, restored.source)
        assertEquals(setOf("storage"), restored.grantedPermissions)
        assertEquals("2.0", restored.manifest.version.text)
    }

    @Test fun signedReleaseRejectsUnsignedReplacementOtherSignerAndRollback() {
        val store = InstallationStore(temporary.newFolder().toPath())
        val archive = signedZip(releaseZip("2.0"))
        val installed = store.installPrepared(store.prepareCrx(archive.inputStream()), emptySet(), null)
        val id = installed.id
        val unsigned = store.prepareZip(releaseZip("9", TestKeys.firstBase64).inputStream())
        val otherSigner = store.prepareCrx(signedZip(releaseZip("9"), TestKeys.second).inputStream())
        for (draft in listOf(unsigned, otherSigner)) {
            assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
                store.installPrepared(draft, emptySet(), id)
            }
        }
        assertInstallFailure(InstallFailure.VERSION_NOT_NEWER) {
            val older = store.prepareCrx(signedZip(releaseZip("1")).inputStream())
            store.installPrepared(older, emptySet(), id)
        }
        assertInstallFailure(InstallFailure.RELEASE_IDENTITY_MISMATCH) {
            val mismatchedManifest = signedZip(releaseZip("9", TestKeys.secondBase64))
            store.prepareCrx(mismatchedManifest.inputStream())
        }
        assertInstallFailure(InstallFailure.CRX_SIGNATURE_REJECTED) {
            store.prepareCrx(archive.inputStream(), expectedStoreId = id)
        }
        val unchanged = store.get(id)
        assertEquals(installed.identity, unchanged.identity)
        assertEquals(installed.verifiedRelease, unchanged.verifiedRelease)
    }

    @Test fun stagingIsRemovedAfterPreviewBadProofAndInterruptedRead() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val archive = signedZip(releaseZip("1"))
        fun assertClean() = Files.newDirectoryStream(root.resolve("tmp")).use {
            assertFalse(it.iterator().hasNext())
        }

        val preview = archive.inputStream().use { store.prepareCrx(it) }
        assertEquals("1", preview.manifest.version.text)
        // A disk-backed preview deliberately keeps one staged snapshot until it
        // is committed or cancelled; the verified CRX spool itself is gone.
        Files.newDirectoryStream(root.resolve("tmp")).use {
            assertEquals(1, it.count { entry -> entry.fileName.toString().startsWith("payload-") })
        }
        preview.discard()
        assertClean()

        val corrupt = archive.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        assertInstallFailure(InstallFailure.CRX_SIGNATURE_REJECTED) { store.prepareCrx(corrupt.inputStream()) }
        assertClean()

        val interrupted = object : FilterInputStream(archive.inputStream()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, length).also { if (it == -1) throw InterruptedIOException("end of test stream") }
        }
        interrupted.use { assertThrows(InterruptedIOException::class.java) { store.prepareCrx(it) } }
        assertClean()
        assertTrue(store.list().isEmpty())
    }

    @Test fun unsignedZipCannotPromoteItselfToStoreAndSafFoldersKeepTheirSource() {
        val root = temporary.newFolder().toPath()
        val store = InstallationStore(root)
        val zip = releaseZip("1")
        val prepared = store.prepareLocal(zip.inputStream(), isDirectory = true)
        val installed = store.installPrepared(prepared, emptySet(), null)
        assertEquals(InstallSource.UNPACKED, InstallationStore(root).get(installed.id).source)
        val state = root.resolve("extensions/${installed.id}/state.json")
        val content = Files.readAllBytes(state).toString(Charsets.UTF_8).replace("UNPACKED", "CHROME_WEB_STORE")
        Files.write(state, content.toByteArray(Charsets.UTF_8))
        assertInstallFailure(InstallFailure.CORRUPT_STATE) { store.get(installed.id) }
    }

    private fun releaseZip(version: String, key: String? = null): ByteArray = zipOf(mapOf(
        "manifest.json" to testManifest(version = version, key = key, permissions = listOf("storage")).toByteArray(),
        "content.js" to TEST_SCRIPT.toByteArray(),
    ))

    private fun signedZip(payload: ByteArray, signer: KeyPair = TestKeys.first): ByteArray {
        val key = signer.public.encoded
        val signedData = field(1, MessageDigest.getInstance("SHA-256").digest(key).copyOf(16))
        val proof = Signature.getInstance("SHA256withRSA").run {
            initSign(signer.private)
            update("CRX3 SignedData\u0000".toByteArray())
            update(le32(signedData.size))
            update(signedData)
            update(payload)
            sign()
        }
        val header = field(2, field(1, key) + field(2, proof)) + field(10000, signedData)
        return "Cr24".toByteArray() + le32(3) + le32(header.size) + header + payload
    }

    private fun field(number: Int, data: ByteArray): ByteArray =
        varint(number * 8 + 2) + varint(data.size) + data

    private fun varint(value: Int): ByteArray = if (value < 128) byteArrayOf(value.toByte())
        else byteArrayOf((value or 128).toByte()) + varint(value ushr 7)

    private fun le32(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * it)).toByte() }
}
