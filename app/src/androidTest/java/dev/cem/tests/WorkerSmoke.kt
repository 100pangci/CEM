package dev.cem.tests

import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.runtime.worker.NativeWorkerEngine
import dev.cem.runtime.worker.WorkerEvent
import dev.cem.runtime.worker.WorkerEventOutcome
import dev.cem.runtime.worker.WorkerLaunch
import dev.cem.runtime.worker.WorkerListener
import dev.cem.runtime.worker.WorkerScript
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs a CEM-owned script only; no Chrome, network or user installation is touched. */
internal object WorkerSmoke {
    fun run() {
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
    }
}
