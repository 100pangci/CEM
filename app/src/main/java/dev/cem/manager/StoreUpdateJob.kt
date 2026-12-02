package dev.cem.manager

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.cem.runtime.install.crx.StoreUpdateRunSummary
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Opt-in job. Only signed Chrome Web Store installs are checked by the repository. */
internal object StoreUpdateSchedule {
    private const val JOB_ID = 0x43454D31
    private const val PREFS = "store-update-v1"
    private const val ENABLED = "enabled"
    private val interval = TimeUnit.DAYS.toMillis(1)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val state = prefs(context)
        if (!enabled) {
            state.edit().putBoolean(ENABLED, false).apply()
            scheduler.cancel(JOB_ID)
            return
        }
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, StoreUpdateJob::class.java))
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .setPeriodic(interval, TimeUnit.HOURS.toMillis(4))
            .build()
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) throw ManagerFailure("UPDATE_SCHEDULE_FAILED")
        state.edit().putBoolean(ENABLED, true).apply()
    }

    fun record(context: Context, summary: StoreUpdateRunSummary) {
        if (summary.busy || !enabled(context)) return
        prefs(context).edit()
            .putLong("lastRun", System.currentTimeMillis())
            .putInt("checked", summary.checked)
            .putInt("updated", summary.updated)
            .putInt("needsApproval", summary.needsApproval)
            .putInt("failed", summary.failed)
            .apply()
    }

    fun lastResult(context: Context): StoreUpdateRunSummary? = prefs(context).let { state ->
        if (!state.contains("lastRun")) null else StoreUpdateRunSummary(
            checked = state.getInt("checked", 0),
            updated = state.getInt("updated", 0),
            needsApproval = state.getInt("needsApproval", 0),
            failed = state.getInt("failed", 0),
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Scheduler-bound service; never performs I/O on the Android main thread. */
class StoreUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!StoreUpdateSchedule.enabled(this) || running != null) return false
        running = scope.launch {
            var retry = false
            try {
                val summary = ManagerRepository.get(applicationContext).tickStoreUpdates()
                retry = summary.busy
                StoreUpdateSchedule.record(this@StoreUpdateJob, summary)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                StoreUpdateSchedule.record(this@StoreUpdateJob, StoreUpdateRunSummary(failed = 1))
                retry = true
            }
            running = null
            jobFinished(params, retry && StoreUpdateSchedule.enabled(this@StoreUpdateJob))
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return StoreUpdateSchedule.enabled(this)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
