package it.lumetv.app.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.*

/** A persisted job lets Android choose a suitable time on an unmetered connection.
 * Only services of the active adult profile with a valid session can be read. */
class OnlineIndexJob : JobService() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = work.launch {
            val index = OnlineSettings.get(applicationContext).index
            supervisorScope { index.request(owner = this).joinAll() }
            if (isActive) jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    override fun onDestroy() {
        work.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val JOB_ID = 0x564f44

        internal fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // Some TVs decline persistent jobs. The foreground checks remain available.
            try {
                if (scheduler.allPendingJobs.none { it.id == JOB_ID }) {
                    scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, OnlineIndexJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                        .setPersisted(true).setPeriodic(OnlineIndex.INTERVAL).build())
                }
            } catch (_: RuntimeException) { /* Job quota or device restriction. */ }
        }

        /** Shared by the automatic catalogue tick and the explicit refresh action. */
        internal fun refresh(context: Context, force: Boolean) {
            val app = context.applicationContext
            val automatic = runCatching {
                app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false
            }.getOrDefault(false)
            val index = OnlineSettings.get(app).index
            if (force || automatic) index.request(force) else index.checkAccess()
        }
    }
}
