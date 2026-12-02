package dev.cem.runtime.install

import dev.cem.runtime.install.crx.Crx3Verifier
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Opt-in landing regression for real, unmodified Chrome Web Store CRX files.
 *
 * These tests never download, execute or retain extension code; they only run
 * the CRX3 proof, stream the ZIP into a disk-backed immutable snapshot, parse
 * the manifest and validate executable resource references. They are skipped
 * unless a sample matrix is explicitly supplied through the environment or JVM
 * system properties, so no local path is committed.
 *
 * Accepted configuration (2 to 6 samples):
 * - `CEM_CRX_SAMPLES` or `-Dcem.crx.samples`: `extensionId=absolutePath`
 *   entries separated by `;` or newline.
 * - `CEM_CRX_SAMPLE_1` .. `CEM_CRX_SAMPLE_6` or
 *   `-Dcem.crx.sample.1` .. `-Dcem.crx.sample.6`: one entry each.
 * - `CEM_ADGUARD_CRX` or `-Dcem.adguard.crx`: convenience alias for the pinned
 *   AdGuard baseline (the generic matrix should be used for every other package).
 *
 * An entry may optionally append expectations as `id|path|totalBytes|
 * largestEntryPath|largestEntryBytes`. Evidence is printed on stdout with the
 * `CEM_CRX_EVIDENCE` prefix; failures print the exact [InstallFailure].
 */
class OfficialCrxInstallTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test(timeout = 900_000L)
    fun officialCrxMatrixInstallsWhenExplicitlyOptedIn() {
        val samples = samples()
        Assume.assumeTrue(
            "Set CEM_CRX_SAMPLES=id=path;id=path (or -Dcem.crx.samples=...) to run",
            samples.isNotEmpty(),
        )
        val failures = mutableListOf<String>()
        samples.forEachIndexed { index, sample -> verify(index + 1, sample, failures) }
        if (failures.isNotEmpty()) {
            fail("Official CRX samples failed:\n" + failures.joinToString("\n"))
        }
    }

    private fun verify(index: Int, sample: Sample, failures: MutableList<String>) {
        val started = System.nanoTime()
        val evidence = try {
            require(InstallPaths.isExtensionId(sample.extensionId)) {
                "sample id is not a valid extension id"
            }
            val path = Path.of(sample.path)
            require(Files.isRegularFile(path)) { "sample file does not exist: ${sample.path}" }
            val root = temporary.newFolder("sample-$index").toPath()
            val store = InstallationStore(root)
            var prepared: InstallationStore.Prepared? = null
            try {
                val draft = Files.newInputStream(path).use { store.prepareCrx(it, sample.extensionId) }
                prepared = draft
                val release = requireNotNull(draft.verifiedRelease) { "missing verified release" }
                val compatibility = draft.compatibility
                require(draft.extensionId == sample.extensionId) { "CRX id does not match the requested sample id" }
                require(draft.source == InstallSource.CHROME_WEB_STORE) { "source is not CHROME_WEB_STORE" }
                require(release.publisherKeySha256 == Crx3Verifier.STORE_PUBLISHER_SHA256) {
                    "store publisher proof is missing or unexpected"
                }
                require(release.packageSha256.matches(Regex("[0-9a-f]{64}"))) { "package digest is malformed" }
                assertTrue("preview must not commit", store.list().isEmpty())
                require(draft.resources.contains("manifest.json")) { "snapshot lost manifest.json" }
                val manifestText = draft.resources.readText("manifest.json")
                require(manifestText.isNotEmpty()) { "manifest.json is empty" }

                sample.expectedTotalBytes?.let { expected ->
                    assertEquals("expanded payload bytes", expected, draft.resources.totalBytes)
                }
                if (sample.largestEntryPath != null && sample.largestEntryBytes != null) {
                    assertEquals(
                        "largest entry size for ${sample.largestEntryPath}",
                        sample.largestEntryBytes,
                        draft.resources.sizeOf(sample.largestEntryPath),
                    )
                }
                val expectedTotal = draft.resources.totalBytes
                val expectedEntries = draft.resources.entryCount

                // Commit the exact previewed snapshot, then prove a fresh store
                // reloads the same package identity, default-disabled state and
                // file-backed resources.
                val installed = store.installPrepared(draft, emptySet(), null)
                require(!installed.enabled) { "a new install must start disabled" }
                require(installed.id == sample.extensionId) { "installed id differs from the package id" }
                require(installed.source == InstallSource.CHROME_WEB_STORE) { "installed source changed" }
                require(installed.verifiedRelease == release) { "installed release proof changed" }
                require(installed.grantedPermissions.isEmpty()) { "no permission may be auto-granted" }
                require(installed.readText("manifest.json") == manifestText) { "installed manifest bytes changed" }

                val reloaded = InstallationStore(root).get(sample.extensionId)
                require(!reloaded.enabled) { "reloaded install must remain disabled" }
                require(reloaded.identity == installed.identity) { "reloaded installation identity changed" }
                require(reloaded.source == InstallSource.CHROME_WEB_STORE) { "reloaded source changed" }
                require(reloaded.verifiedRelease == release) { "reloaded release proof changed" }
                require(reloaded.compatibility != null) { "reloaded compatibility view is missing" }
                require(reloaded.readText("manifest.json") == manifestText) { "reloaded manifest bytes changed" }
                require(reloaded.resources.entryCount == expectedEntries) { "reloaded entry count changed" }
                require(reloaded.resources.totalBytes == expectedTotal) { "reloaded payload size changed" }

                "CEM_CRX_EVIDENCE index=$index id=${sample.extensionId} result=OK" +
                    " source=${installed.source}" +
                    " packageSha256=${release.packageSha256}" +
                    " publisherKeySha256=${release.publisherKeySha256}" +
                    " manifestVersion=${draft.manifest.manifestVersion}" +
                    " version=${draft.manifest.version.text}" +
                    " declaredPermissions=${compatibility.permissions.size}" +
                    " unsupported=${compatibility.unsupported.size}" +
                    " entries=$expectedEntries" +
                    " totalBytes=$expectedTotal" +
                    " snapshotBytes=${draft.staged.index.fileSize}" +
                    " generation=${installed.generation}" +
                    " reloadedEntries=${reloaded.resources.entryCount}" +
                    " reloadedTotalBytes=${reloaded.resources.totalBytes}" +
                    " elapsedMs=${elapsedMs(started)}"
            } finally {
                prepared?.discard()
                runCatching { root.toFile().deleteRecursively() }
            }
        } catch (error: Throwable) {
            val detail = when (error) {
                is InstallException -> buildString {
                    append(error.failure.name)
                    append(':').append(error.message)
                    if (error.manifestIssues.isNotEmpty()) {
                        append(" issues=")
                        append(error.manifestIssues.joinToString(",") { "${it.code.name}@${it.path}" })
                    }
                }
                else -> "${error.javaClass.simpleName}:${error.message}"
            }
            "CEM_CRX_EVIDENCE index=$index id=${sample.extensionId} result=ERROR" +
                " error=$detail elapsedMs=${elapsedMs(started)}"
        }
        println(evidence)
        if (evidence.contains(" result=ERROR")) failures += evidence
    }

    private fun samples(): List<Sample> {
        val result = LinkedHashMap<String, Sample>()
        val matrix = setting("CEM_CRX_SAMPLES", "cem.crx.samples")
        if (!matrix.isNullOrBlank()) {
            for (line in matrix.split(';', '\n', '\r')) {
                parseEntry(line)?.let { result[it.extensionId] = it }
            }
        }
        for (index in 1..6) {
            val value = setting("CEM_CRX_SAMPLE_$index", "cem.crx.sample.$index")
            if (!value.isNullOrBlank()) {
                parseEntry(value)?.let { result[it.extensionId] = it }
            }
        }
        setting("CEM_ADGUARD_CRX", "cem.adguard.crx")?.let {
            result[ADGUARD_ID] = Sample(
                ADGUARD_ID,
                it,
                expectedTotalBytes = 153_764_035L,
                largestEntryPath = "filters/declarative/ruleset_3/ruleset_3.json",
                largestEntryBytes = 24_974_893L,
            )
        }
        return result.values.toList()
    }

    private fun setting(environment: String, property: String): String? =
        System.getenv(environment)?.takeIf { it.isNotBlank() }
            ?: System.getProperty(property)?.takeIf { it.isNotBlank() }

    private fun parseEntry(raw: String): Sample? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if ('|' in value) {
            val parts = value.split('|').map { it.trim() }
            require(parts.size in 2..5) { "sample entry must be id|path[|totalBytes|largestPath|largestBytes]" }
            return Sample(
                extensionId = parts[0],
                path = parts[1],
                expectedTotalBytes = parts.getOrNull(2)?.toLongOrNull(),
                largestEntryPath = parts.getOrNull(3)?.takeIf { it.isNotEmpty() },
                largestEntryBytes = parts.getOrNull(4)?.toLongOrNull(),
            )
        }
        val separator = value.indexOf('=')
        require(separator > 0) { "sample entry must be extensionId=absolutePath" }
        return Sample(
            extensionId = value.substring(0, separator).trim(),
            path = value.substring(separator + 1).trim(),
        )
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000L

    private data class Sample(
        val extensionId: String,
        val path: String,
        val expectedTotalBytes: Long? = null,
        val largestEntryPath: String? = null,
        val largestEntryBytes: Long? = null,
    )

    private companion object {
        const val ADGUARD_ID = "bgnkhhnnamicmpeenaelnjfhikgbkllg"
    }
}
