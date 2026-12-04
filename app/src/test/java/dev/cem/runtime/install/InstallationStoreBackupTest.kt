package dev.cem.runtime.install

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Signature
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallationStoreBackupTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun newRoot(name: String): Path = temporary.newFolder(name).toPath()

    @Test
    fun roundTripPreservesIdentityAndExactSnapshotsButDropsArchivedAuthority() {
        val sourceRoot = newRoot("source")
        val source = InstallationStore(sourceRoot)
        val unsigned = installZip(
            store = source,
            manifest = testManifest("unsigned", permissions = listOf("storage")),
            granted = setOf("storage"),
        )
        val enabledUnsigned = source.setEnabled(unsigned.id, true)

        val signedPayload = zipOf(
            mapOf(
                "manifest.json" to testManifest("signed", permissions = listOf("storage")).toByteArray(),
                "content.js" to TEST_SCRIPT.toByteArray(),
            ),
        )
        val signedDraft = source.prepareCrx(signedCrx(signedPayload).inputStream())
        val signed = source.installPrepared(signedDraft, setOf("storage"), null)
        val enabledSigned = source.setEnabled(signed.id, true)
        assertEquals(InstallSource.SIGNED_CRX, enabledSigned.source)
        assertTrue(enabledSigned.verifiedRelease != null)

        val original = listOf(enabledUnsigned, enabledSigned).associateBy { it.id }
        val outputClosed = booleanArrayOf(false)
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                outputClosed[0] = true
                super.close()
            }
        }
        source.backupTo(output)
        assertFalse("backup must leave the caller output open", outputClosed[0])
        val archive = output.toByteArray()

        val destinationRoot = newRoot("destination")
        val destination = InstallationStore(destinationRoot)
        val inputClosed = booleanArrayOf(false)
        val input = object : ByteArrayInputStream(archive) {
            override fun close() {
                inputClosed[0] = true
                super.close()
            }
        }
        val restored = destination.restoreFrom(input).associateBy { it.id }
        assertFalse("restore must leave the caller input open", inputClosed[0])
        assertEquals(original.keys, restored.keys)

        for ((id, previous) in original) {
            val current = restored.getValue(id)
            assertEquals(previous.identity, current.identity)
            assertFalse("backups cannot reactivate archived installations", current.enabled)
            assertTrue("backups cannot reapply archived grants", current.grantedPermissions.isEmpty())
            assertEquals(previous.generation + 1L, current.generation)
            assertArrayEquals(
                snapshotBytes(sourceRoot, previous),
                snapshotBytes(destinationRoot, current),
            )
            assertEquals(TEST_SCRIPT, current.readText("content.js"))
        }

        val restoredSigned = restored.getValue(enabledSigned.id)
        assertEquals(InstallSource.ZIP, restoredSigned.source)
        assertNull("the backup has no CRX proof to verify", restoredSigned.verifiedRelease)
        assertEquals(enabledSigned.identity, InstallationStore(destinationRoot).get(enabledSigned.id).identity)
    }

    @Test
    fun corruptArchiveIsRejectedBeforeCommitAndExistingDestinationIsNeverOverwritten() {
        val source = InstallationStore(newRoot("source"))
        installZip(source, testManifest("first"))
        installZip(source, testManifest("second"))
        val archive = ByteArrayOutputStream().also(source::backupTo).toByteArray()

        val firstStateLengthOffset = BACKUP_HEADER_BYTES.toInt() + EXTENSION_ID_BYTES
        val stateLength = ByteBuffer.wrap(archive, firstStateLengthOffset, Int.SIZE_BYTES).int
        val snapshotLengthOffset = firstStateLengthOffset + Int.SIZE_BYTES + stateLength
        val snapshotDataOffset = snapshotLengthOffset + Long.SIZE_BYTES + SHA256_BYTES
        val corruptSnapshot = archive.copyOf().apply {
            this[snapshotDataOffset] = (this[snapshotDataOffset].toInt() xor 1).toByte()
        }
        val emptyRoot = newRoot("empty-destination")
        val emptyDestination = InstallationStore(emptyRoot)
        assertInstallFailure(InstallFailure.INVALID_ARCHIVE) {
            emptyDestination.restoreFrom(ByteArrayInputStream(corruptSnapshot))
        }
        assertTrue(emptyDestination.list().isEmpty())
        Files.newDirectoryStream(emptyRoot.resolve("tmp")).use { assertFalse(it.iterator().hasNext()) }

        val existingRoot = newRoot("existing-destination")
        val existingDestination = InstallationStore(existingRoot)
        val existing = installZip(existingDestination, testManifest("keep"))
        val existingSnapshot = snapshotBytes(existingRoot, existing)
        val existingState = Files.readAllBytes(existingRoot.resolve("extensions/${existing.id}/state.json"))
        assertInstallFailure(InstallFailure.ALREADY_INSTALLED) {
            existingDestination.restoreFrom(ByteArrayInputStream(archive))
        }
        assertArrayEquals(existingSnapshot, snapshotBytes(existingRoot, existing))
        assertTrue(existingState.contentEquals(Files.readAllBytes(existingRoot.resolve("extensions/${existing.id}/state.json"))))
    }

    @Test
    fun backupAndRestoreKeepLegacySnapshotBytesAndMigrateLegacyStateSafely() {
        val sourceRoot = newRoot("legacy-source")
        val source = InstallationStore(sourceRoot)
        val installed = installZip(source)
        val directory = sourceRoot.resolve("extensions/${installed.id}")
        val legacySnapshot = directory.resolve(installed.snapshotName)
        writeLegacySnapshot(
            legacySnapshot,
            linkedMapOf(
                "manifest.json" to testManifest().toByteArray(),
                "content.js" to TEST_SCRIPT.toByteArray(),
            ),
        )
        Files.write(
            directory.resolve("state.json"),
            """{"schema":1,"extensionId":"${installed.id}","installationId":"${installed.identity.installationId}","generation":1,"enabled":true,"grantedPermissions":[],"snapshot":"${installed.snapshotName}","keyFingerprint":null}"""
                .toByteArray(Charsets.UTF_8),
        )
        val exactLegacySnapshot = Files.readAllBytes(legacySnapshot)
        val archive = ByteArrayOutputStream().also(source::backupTo).toByteArray()

        val destinationRoot = newRoot("legacy-destination")
        val restored = InstallationStore(destinationRoot)
            .restoreFrom(ByteArrayInputStream(archive))
            .single()

        assertEquals(installed.identity, restored.identity)
        assertFalse(restored.enabled)
        assertEquals(2L, restored.generation)
        assertEquals(TEST_SCRIPT, restored.readText("content.js"))
        assertTrue(
            exactLegacySnapshot.contentEquals(
                snapshotBytes(destinationRoot, restored),
            ),
        )
        val migratedState = Files.readAllBytes(
            destinationRoot.resolve("extensions/${restored.id}/state.json"),
        ).toString(Charsets.UTF_8)
        assertTrue("restored state is rewritten to the current schema", migratedState.contains("\"schema\":2"))
    }

    @Test
    fun backupParserEnforcesConfiguredByteLimitBeforeAnyInstallationIsCommitted() {
        val source = InstallationStore(newRoot("source"))
        installZip(source)
        val archive = ByteArrayOutputStream().also(source::backupTo).toByteArray()
        val destination = InstallationStore(
            newRoot("bounded-destination"),
            InstallLimits(maxBackupBytes = 48L),
        )

        assertInstallFailure(InstallFailure.LIMIT_EXCEEDED) {
            destination.restoreFrom(ByteArrayInputStream(archive))
        }
        assertTrue(destination.list().isEmpty())
    }

    private fun snapshotBytes(root: Path, installed: InstalledExtension): ByteArray =
        Files.readAllBytes(root.resolve("extensions/${installed.id}/${installed.snapshotName}"))

    private fun signedCrx(payload: ByteArray, signer: KeyPair = TestKeys.first): ByteArray {
        val key = signer.public.encoded
        val signedData = field(1, MessageDigest.getInstance("SHA-256").digest(key).copyOf(16))
        val proof = Signature.getInstance("SHA256withRSA").run {
            initSign(signer.private)
            update("CRX3 SignedData\u0000".toByteArray(Charsets.US_ASCII))
            update(le32(signedData.size))
            update(signedData)
            update(payload)
            sign()
        }
        val header = field(2, field(1, key) + field(2, proof)) + field(10000, signedData)
        return "Cr24".toByteArray(Charsets.US_ASCII) + le32(3) + le32(header.size) + header + payload
    }

    private fun field(number: Int, bytes: ByteArray): ByteArray =
        varint(number * 8 + 2) + varint(bytes.size) + bytes

    private fun varint(value: Int): ByteArray = if (value < 128) {
        byteArrayOf(value.toByte())
    } else {
        byteArrayOf((value or 128).toByte()) + varint(value ushr 7)
    }

    private fun le32(value: Int): ByteArray =
        ByteArray(Int.SIZE_BYTES) { (value ushr (8 * it)).toByte() }

    private companion object {
        const val BACKUP_HEADER_BYTES = 16
        const val EXTENSION_ID_BYTES = 32
        const val SHA256_BYTES = 32
    }
}
