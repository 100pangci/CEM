package dev.cem.tests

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
                backend = dev.cem.runtime.worker.isolated.IsolatedQuickJsWorkerBackend(context, sourceResolver),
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
                val profile = ProfileKey("isolated-worker-runtime-smoke")
                check(runtime.openDocument(
                    DocumentObservation(
                        session = TransportSessionId("isolated-worker-runtime-session"),
                        profile = profile,
                        frame = FrameKey("isolated-worker-runtime-frame"),
                        document = DocumentKey("isolated-worker-runtime-document"),
                        stableProfileId = UUID.randomUUID(),
                        url = "https://example.test/isolated-worker-runtime-smoke",
                        isMainFrame = true,
                    ),
                ) != null) { "Runtime rejected the isolated worker fixture document" }
                fun dispatchAndAwait(event: WorkerEvent) {
                    val dispatch = runtime.dispatchBackgroundEvent(installed.id, profile, event)
                    check(dispatch is WorkerDispatchResult.Accepted) {
                        "Runtime rejected the isolated worker fixture event: $dispatch"
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                    while (System.nanoTime() < deadline) {
                        val snapshot = runtime.backgroundWorkerSnapshot(installed.id, profile)
                            ?: error("Runtime lost the isolated worker registration")
                        snapshot.lastFailure?.let { error("Isolated worker failed: ${snapshot.lastFailure}") }
                        if (snapshot.state == WorkerState.RUNNING && snapshot.queuedEvents == 0 &&
                            snapshot.inFlightEventId == null
                        ) return
                        Thread.sleep(20)
                    }
                    error("Committed snapshot module event did not settle in isolatedProcess")
                }
                dispatchAndAwait(WorkerEvent("fixture.module", """{"value":42}"""))
                dispatchAndAwait(WorkerEvent("fixture.verifyStorageEvent", "{}"))
            } finally {
                runtime.close()
            }
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun installedModulePackage(useApis: Boolean = false): ByteArray = java.io.ByteArrayOutputStream().also { output ->
        val permissions = if (useApis) """, "permissions":["storage"]""" else ""
        val apiListeners = if (useApis) """
            let observedStorageEvents = 0;
            let firstChangeMatches = false;
            function onChanged(changes, area) {
              observedStorageEvents++;
              firstChangeMatches = area === 'local' && changes.fixtureAnswer?.newValue === answer;
              chrome.storage.onChanged.removeListener(onChanged);
            }
            chrome.storage.onChanged.addListener(onChanged);
            addEventListener('fixture.verifyStorageEvent', () => {
              if (observedStorageEvents !== 1 || !firstChangeMatches) throw new Error('storage event mismatch');
            });
        """.trimIndent() else ""
        val apiChecks = if (useApis) """
            if (typeof fetch !== 'undefined') throw new Error('ungranted Worker networking');
            const local = chrome.storage.local;
            await local.set({ fixtureAnswer: answer });
            await local.set({ fixtureOther: true });
            const stored = await new Promise(resolve => local.get('fixtureAnswer', resolve));
            if (stored.fixtureAnswer !== answer) throw new Error('isolated storage round-trip failed');
            const platform = await chrome.runtime.getPlatformInfo();
            if (platform.os !== 'android') throw new Error('unexpected owner platform');
            await new Promise((resolve, reject) => local.get(17, () => {
              if (chrome.runtime.lastError?.message) resolve();
              else reject(new Error('callback did not receive lastError'));
            }));
            if (chrome.runtime.lastError !== undefined) throw new Error('lastError escaped callback');
        """.trimIndent() else ""
        ZipOutputStream(output).use { zip ->
            mapOf(
                "manifest.json" to """{"manifest_version":3,"name":"CEM worker runtime smoke","version":"1","background":{"service_worker":"worker/entry.mjs","type":"module"}$permissions}""",
                "worker/entry.mjs" to """
                    import { answer } from "./answer.mjs";
                    $apiListeners
                    addEventListener('fixture.module', async ({ data }) => {
                      if (JSON.parse(data).value !== answer) throw new Error('installed module mismatch');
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
