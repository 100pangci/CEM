package dev.cem.tests

import android.util.Log
import dev.cem.contract.DocumentKey
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.runtime.DocumentObservation
import dev.cem.runtime.ExtensionRuntime
import dev.cem.runtime.install.InstallationStore
import dev.cem.runtime.manifest.RunAt
import dev.cem.runtime.platform.WorkerPlatform
import dev.cem.runtime.storage.LocalStorage
import dev.cem.runtime.worker.InstalledWorkerSourceResolver
import dev.cem.runtime.worker.NativeWorkerBackend
import dev.cem.runtime.worker.NativeWorkerEngine
import dev.cem.runtime.worker.WorkerDispatchResult
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerEventOutcome
import dev.cem.runtime.worker.WorkerLaunch
import dev.cem.runtime.worker.WorkerListener
import dev.cem.runtime.worker.WorkerModuleResolver
import dev.cem.runtime.worker.WorkerScript
import dev.cem.runtime.worker.WorkerSourceResolver
import dev.cem.runtime.worker.WorkerState
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Runs a CEM-owned script only; no Chrome, network or user installation is touched. */
internal object WorkerSmoke {
    fun run(cacheDirectory: Path) {
        check(NativeWorkerEngine.isAvailable) { "QuickJS JNI library is unavailable" }
        val callbacks = LinkedBlockingQueue<String>()
        val worker = NativeWorkerEngine.open(
            WorkerLaunch(InstallationRef(ExtensionInstallation("a".repeat(32), "fixture"), 1), ProfileKey("fixture"), "worker.js"),
            WorkerScript(
                """
                if (typeof chrome !== 'undefined' || typeof fetch !== 'undefined' || typeof require !== 'undefined') {
                  throw new Error('ambient host API');
                }
                addEventListener('fixture.event', async ({ data }) => {
                  await new Promise(resolve => setTimeout(resolve, 10));
                  if (JSON.parse(data).value !== '隔离') throw new Error('wrong payload');
                });
                """.trimIndent().encodeToByteArray(),
                "worker.js",
            ),
            object : WorkerListener {
                override fun onStarted() { callbacks.add("STARTED") }
                override fun onStartFailed(reason: String) { callbacks.add("START_FAILED:$reason") }
                override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) {
                    callbacks.add(if (outcome == WorkerEventOutcome.Completed) "COMPLETED:$eventId" else "$outcome")
                }
                override fun onExited(reason: String) { callbacks.add("EXITED") }
            },
        )
        fun await(expected: String) {
            val actual = callbacks.poll(12, TimeUnit.SECONDS)
            check(expected == actual) { "Worker fixture expected $expected, got $actual" }
        }
        try {
            worker.start()
            await("STARTED")
            worker.deliver(1, WorkerEvent("fixture.event", """{"value":"隔离"}"""))
            await("COMPLETED:1")
        } finally {
            worker.terminate()
        }
        await("EXITED")
        runModuleImport()
        runInstalledSnapshotModule(cacheDirectory)
    }

    private fun runModuleImport() {
        val callbacks = LinkedBlockingQueue<String>()
        val worker = NativeWorkerEngine.open(
            WorkerLaunch(
                InstallationRef(ExtensionInstallation("b".repeat(32), "fixture-module"), 1),
                ProfileKey("fixture-module"),
                "worker/entry.mjs",
            ),
            WorkerScript(
                """
                import { answer } from "./answer.mjs";
                addEventListener('fixture.module', () => {
                  if (answer !== 42) throw new Error('module export mismatch');
                });
                """.trimIndent().encodeToByteArray(),
                "worker/entry.mjs",
                isModule = true,
                moduleResolver = WorkerModuleResolver { path ->
                    if (path == "worker/answer.mjs") "export const answer = 42;".encodeToByteArray() else null
                },
            ),
            object : WorkerListener {
                override fun onStarted() { callbacks.add("STARTED") }
                override fun onStartFailed(reason: String) { callbacks.add("START_FAILED:$reason") }
                override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) {
                    callbacks.add(if (outcome == WorkerEventOutcome.Completed) "COMPLETED:$eventId" else "$outcome")
                }
                override fun onExited(reason: String) { callbacks.add("EXITED") }
            },
        )
        fun await(expected: String) {
            val actual = callbacks.poll(12, TimeUnit.SECONDS)
            check(expected == actual) { "Module worker fixture expected $expected, got $actual" }
        }
        try {
            worker.start()
            await("STARTED")
            worker.deliver(2, WorkerEvent("fixture.module", "{}"))
            await("COMPLETED:2")
        } finally {
            worker.terminate()
        }
        await("EXITED")
    }

    fun runIsolatedProcess(context: android.content.Context) {
        val entry = """
            import { answer } from "./answer.mjs";
            addEventListener('fixture.isolated', ({ data }) => {
              if (JSON.parse(data).value !== answer) throw new Error('isolated module mismatch');
            });
        """.trimIndent().encodeToByteArray()
        val answer = "export const answer = 42;".encodeToByteArray()
        val modules = mapOf("worker/entry.mjs" to entry, "worker/answer.mjs" to answer)
        val script = WorkerScript(
            entry,
            "worker/entry.mjs",
            isModule = true,
            moduleResolver = WorkerModuleResolver { modules[it]?.copyOf() },
            moduleSources = modules,
        )
        val callbacks = LinkedBlockingQueue<String>()
        val backend = dev.cem.runtime.worker.isolated.IsolatedQuickJsWorkerBackend(
            context,
            WorkerSourceResolver { script },
        )
        val worker = backend.create(
            WorkerLaunch(
                InstallationRef(ExtensionInstallation("c".repeat(32), "isolated-worker-smoke"), 1),
                ProfileKey("isolated-worker-smoke"),
                "worker/entry.mjs",
            ),
            object : WorkerListener {
                override fun onStarted() { callbacks.add("STARTED") }
                override fun onStartFailed(reason: String) { callbacks.add("START_FAILED:$reason") }
                override fun onEventSettled(eventId: Long, outcome: WorkerEventOutcome) {
                    callbacks.add(if (outcome == WorkerEventOutcome.Completed) "COMPLETED:$eventId" else "FAILED:$outcome")
                }
                override fun onExited(reason: String) { callbacks.add("EXITED") }
            },
        )
        fun await(expected: String) {
            val actual = callbacks.poll(12, TimeUnit.SECONDS)
            check(expected == actual) { "Isolated worker expected $expected, got $actual" }
        }
        try {
            worker.start()
            await("STARTED")
            worker.deliver(3, WorkerEvent("fixture.isolated", """{"value":42}"""))
            await("COMPLETED:3")
            worker.terminate()
            await("EXITED")
        } finally {
            backend.close()
        }
        runIsolatedInstalledSnapshot(context)
    }

    private fun runInstalledSnapshotModule(cacheDirectory: Path) {
        val root = Files.createTempDirectory(cacheDirectory, "cem-worker-runtime-smoke-")
        try {
            val store = InstallationStore(Files.createDirectories(root.resolve("store")))
            val sourceResolver = InstalledWorkerSourceResolver(store)
            val platform = WorkerPlatform(
                backend = NativeWorkerBackend(sourceResolver),
                sourcePreparer = sourceResolver,
            )
            val runtime = ExtensionRuntime(
                registry = store,
                storage = LocalStorage(Files.createDirectories(root.resolve("storage"))),
                verifiedTimings = emptySet<RunAt>(),
                platform = platform,
            )
            try {
                val draft = runtime.installZip(installedModulePackage().inputStream())
                val installed = runtime.setEnabled(draft.id, true)
                val profile = ProfileKey("worker-runtime-smoke")
                check(runtime.openDocument(
                    DocumentObservation(
                        session = TransportSessionId("worker-runtime-session"),
                        profile = profile,
                        frame = FrameKey("worker-runtime-frame"),
                        document = DocumentKey("worker-runtime-document"),
                        stableProfileId = UUID.randomUUID(),
                        url = "https://example.test/worker-runtime-smoke",
                        isMainFrame = true,
                    ),
                ) != null) { "Runtime rejected the worker fixture document" }
                val dispatch = runtime.dispatchBackgroundEvent(
                    installed.id,
                    profile,
                    WorkerEvent("fixture.module", """{"value":42}"""),
                )
                check(dispatch is WorkerDispatchResult.Accepted) { "Runtime rejected the fixture worker event: $dispatch" }

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                var settled = false
                while (System.nanoTime() < deadline) {
                    val snapshot = runtime.backgroundWorkerSnapshot(installed.id, profile)
                        ?: error("Runtime lost the committed worker registration")
                    snapshot.lastFailure?.let { error("Runtime worker failed: $it") }
                    if (snapshot.state == WorkerState.RUNNING && snapshot.queuedEvents == 0 &&
                        snapshot.inFlightEventId == null
                    ) {
                        settled = true
                        break
                    }
                    Thread.sleep(20)
                }
                check(settled) { "Installed-snapshot module event did not settle" }
            } finally {
                runtime.close()
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun runIsolatedInstalledSnapshot(context: android.content.Context) {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "cem-isolated-worker-runtime-smoke-")
        try {
            val store = InstallationStore(Files.createDirectories(root.resolve("store")))
            val sourceResolver = InstalledWorkerSourceResolver(store)
            val platform = WorkerPlatform(
                backend = dev.cem.runtime.worker.isolated.IsolatedQuickJsWorkerBackend(
                    context,
                    sourceResolver,
                    timingDiagnostics = true,
                ),
                sourcePreparer = sourceResolver,
            )
            val runtime = ExtensionRuntime(
                registry = store,
                storage = LocalStorage(Files.createDirectories(root.resolve("storage"))),
                verifiedTimings = emptySet<RunAt>(),
                platform = platform,
            )
            try {
                val draft = runtime.installZip(installedModulePackage(useApis = true).inputStream(), setOf("storage"))
                val installed = runtime.setEnabled(draft.id, true)
                val profiles = listOf(
                    ProfileKey("isolated-worker-runtime-primary") to UUID.randomUUID(),
                    ProfileKey("isolated-worker-runtime-secondary") to UUID.randomUUID(),
                )
                profiles.forEachIndexed { index, (profile, stableProfileId) ->
                    check(runtime.openDocument(
                        DocumentObservation(
                            session = TransportSessionId("isolated-worker-runtime-session-$index"),
                            profile = profile,
                            frame = FrameKey("isolated-worker-runtime-frame-$index"),
                            document = DocumentKey("isolated-worker-runtime-document-$index"),
                            stableProfileId = stableProfileId,
                            url = "https://example.test/isolated-worker-runtime-smoke-$index",
                            isMainFrame = true,
                        ),
                    ) != null) { "Runtime rejected an isolated worker fixture profile" }
                }
                fun dispatchAndAwait(
                    profile: ProfileKey,
                    event: WorkerEvent,
                    reportTiming: Boolean = false,
                    extensionId: String = installed.id,
                ) {
                    val startedAt = System.nanoTime()
                    val dispatch = runtime.dispatchBackgroundEvent(extensionId, profile, event)
                    check(dispatch is WorkerDispatchResult.Accepted) {
                        "Runtime rejected the isolated worker fixture event: $dispatch"
                    }
                    val deadline = startedAt + TimeUnit.SECONDS.toNanos(12)
                    var runningAt: Long? = null
                    while (System.nanoTime() < deadline) {
                        val snapshot = runtime.backgroundWorkerSnapshot(extensionId, profile)
                            ?: error("Runtime lost the isolated worker registration")
                        snapshot.lastFailure?.let { error("Isolated worker failed: ${snapshot.lastFailure}") }
                        if (snapshot.state == WorkerState.RUNNING && runningAt == null) runningAt = System.nanoTime()
                        if (snapshot.state == WorkerState.RUNNING && snapshot.queuedEvents == 0 &&
                            snapshot.inFlightEventId == null
                        ) {
                            if (reportTiming) {
                                val finishedAt = System.nanoTime()
                                val startupMillis = runningAt?.let { (it - startedAt) / 1_000_000L } ?: -1L
                                val totalMillis = (finishedAt - startedAt) / 1_000_000L
                                Log.i(
                                    "CemWorkerSmoke",
                                    "isolated_worker first_dispatch_to_running_ms=$startupMillis first_dispatch_to_idle_ms=$totalMillis",
                                )
                            }
                            return
                        }
                        Thread.sleep(20)
                    }
                    error("Committed snapshot module event did not settle in isolatedProcess")
                }
                val primary = profiles.first().first
                val secondary = profiles.last().first
                dispatchAndAwait(primary, WorkerEvent("fixture.module", """{"value":42,"profile":"primary"}"""), reportTiming = true)
                dispatchAndAwait(primary, WorkerEvent("fixture.verifyIdentity", """{"id":"${installed.id}"}"""))
                dispatchAndAwait(primary, WorkerEvent("fixture.verifyStorageEvent", "{}"))
                dispatchAndAwait(secondary, WorkerEvent("fixture.module", """{"value":42,"profile":"secondary"}"""))
                dispatchAndAwait(secondary, WorkerEvent("fixture.verifyStorageEvent", "{}"))
                dispatchAndAwait(primary, WorkerEvent("fixture.verifyProfile", """{"profile":"primary"}"""))
                dispatchAndAwait(secondary, WorkerEvent("fixture.verifyProfile", """{"profile":"secondary"}"""))

                runtime.setEnabled(installed.id, false)
                runtime.setEnabled(installed.id, true)
                dispatchAndAwait(primary, WorkerEvent("fixture.verifyGeneration", "{}"))
                dispatchAndAwait(secondary, WorkerEvent("fixture.verifyGeneration", "{}"))

                val ungranted = runtime.installZip(installedModulePackage(isolatedWithoutGrant = true).inputStream())
                runtime.setEnabled(ungranted.id, true)
                dispatchAndAwait(primary, WorkerEvent("fixture.module", """{"value":42}"""), extensionId = ungranted.id)
            } finally {
                runtime.close()
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun installedModulePackage(
        useApis: Boolean = false,
        isolatedWithoutGrant: Boolean = false,
    ): ByteArray = java.io.ByteArrayOutputStream().also { output ->
        val permissions = if (useApis || isolatedWithoutGrant) """, "permissions":["storage"]""" else ""
        val apiListeners = if (useApis) """
            let localChangeSeen = false;
            let sessionChangeSeen = false;
            let expectedSessionValue;
            function onChanged(changes, area) {
              if (area === 'local' && changes.fixtureAnswer?.newValue === answer) localChangeSeen = true;
              if (area === 'session' && changes.fixtureProfile?.newValue === expectedSessionValue) sessionChangeSeen = true;
            }
            browser.storage.onChanged.addListener(onChanged);
            addEventListener('fixture.verifyStorageEvent', () => {
              if (!localChangeSeen || !sessionChangeSeen) throw new Error('storage event mismatch');
            });
            addEventListener('fixture.verifyProfile', async ({ data }) => {
              const expected = JSON.parse(data).profile;
              const stored = await browser.storage.session.get('fixtureProfile');
              if (stored.fixtureProfile !== expected) throw new Error('storage profile partition mismatch');
            });
            addEventListener('fixture.verifyGeneration', async () => {
              const session = await browser.storage.session.get('fixtureProfile');
              if (Object.hasOwn(session, 'fixtureProfile')) throw new Error('session storage survived generation change');
              const local = await browser.storage.local.get('fixtureAnswer');
              if (local.fixtureAnswer !== answer) throw new Error('local storage did not survive generation change');
            });
        """.trimIndent() else ""
        val identityChecks = if (useApis || isolatedWithoutGrant) """
            const manifest = chrome.runtime.getManifest();
            if (chrome.runtime.getVersion() !== '1' || manifest.name !== 'CEM worker runtime smoke' ||
                manifest.background.service_worker !== 'worker/entry.mjs' || typeof chrome.runtime.getURL !== 'undefined') {
              throw new Error('worker launch metadata mismatch');
            }
            manifest.background.service_worker = 'tampered';
            if (chrome.runtime.getManifest().background.service_worker !== 'worker/entry.mjs') {
              throw new Error('manifest is not an independent copy');
            }
            addEventListener('fixture.verifyIdentity', ({ data }) => {
              if (chrome.runtime.id !== JSON.parse(data).id || browser.runtime.id !== chrome.runtime.id) {
                throw new Error('worker installation ID mismatch');
              }
            });
        """.trimIndent() else ""
        val apiChecks = if (useApis) """
            if (typeof fetch !== 'undefined') throw new Error('ungranted Worker networking');
            if (typeof browser !== 'object' || browser !== chrome) throw new Error('browser alias mismatch');
            if (browser.storage.onChanged !== chrome.storage.onChanged) throw new Error('browser event alias mismatch');
            const session = browser.storage.session;
            const prior = await session.get('fixtureProfile');
            if (Object.hasOwn(prior, 'fixtureProfile')) throw new Error('session storage crossed profiles');
            expectedSessionValue = eventData.profile;
            const setPromise = session.set({ fixtureProfile: eventData.profile });
            if (!(setPromise instanceof Promise)) throw new Error('session.set did not return a Promise');
            await setPromise;
            const storedSession = session.get('fixtureProfile');
            if (!(storedSession instanceof Promise)) throw new Error('session.get did not return a Promise');
            if ((await storedSession).fixtureProfile !== eventData.profile) throw new Error('session storage round-trip failed');
            await browser.storage.local.set({ fixtureAnswer: answer });
            await browser.storage.local.set({ fixtureOther: true });
            const stored = await new Promise(resolve => browser.storage.local.get('fixtureAnswer', resolve));
            if (stored.fixtureAnswer !== answer) throw new Error('isolated storage callback round-trip failed');
            const platform = await browser.runtime.getPlatformInfo();
            if (platform.os !== 'android') throw new Error('unexpected owner platform');
            const bounded = await session.set({ oversized: 'x'.repeat(66 * 1024) }).then(
              () => false,
              error => error.message === 'Extension API request is too large.'
            );
            if (!bounded || Object.hasOwn(await session.get('oversized'), 'oversized')) {
              throw new Error('oversized storage request was not rejected before mutation');
            }
            await new Promise((resolve, reject) => browser.storage.local.get(17, () => {
              if (chrome.runtime.lastError?.message) resolve();
              else reject(new Error('callback did not receive lastError'));
            }));
            if (chrome.runtime.lastError !== undefined) throw new Error('lastError escaped callback');
        """.trimIndent() else if (isolatedWithoutGrant) """
            if (typeof fetch !== 'undefined') throw new Error('ungranted Worker networking');
            if (typeof browser !== 'object' || browser !== chrome) throw new Error('browser alias mismatch');
            if (typeof browser.storage !== 'undefined') throw new Error('storage escaped permission gate');
            const platform = await browser.runtime.getPlatformInfo();
            if (platform.os !== 'android') throw new Error('unexpected owner platform');
        """.trimIndent() else """
            if (typeof browser !== 'undefined' || typeof chrome !== 'undefined') throw new Error('ambient host API');
        """.trimIndent()
        ZipOutputStream(output).use { zip ->
            mapOf(
                "manifest.json" to """{"manifest_version":3,"name":"CEM worker runtime smoke","version":"1","background":{"service_worker":"worker/entry.mjs","type":"module"}$permissions}""",
                "worker/entry.mjs" to """
                    import { answer } from "./answer.mjs";
                    $identityChecks
                    $apiListeners
                    addEventListener('fixture.module', async ({ data }) => {
                      const eventData = JSON.parse(data);
                      if (eventData.value !== answer) throw new Error('installed module mismatch');
                      $apiChecks
                    });
                """.trimIndent(),
                "worker/answer.mjs" to "export const answer = 42;",
            ).forEach { (path, contents) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(contents.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
