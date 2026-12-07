package com.vscodroid.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.vscodroid.util.Logger
import java.util.concurrent.TimeUnit

/**
 * The second net under the restart alarm: a periodic check that brings the
 * server back when the one-shot alarm was lost or its start was refused.
 *
 * The alarm in [ServerKeepAlive] recovers a swipe or a kill once, two
 * seconds out. If that one shot is lost -- the alarm never fires, or the
 * start it asks for is refused -- nothing else tries again, and the server
 * sits dead until the user opens the app. That is the state Darren found
 * it in. This worker runs every fifteen minutes (the shortest interval
 * WorkManager allows) and asks the same question the receiver asks: was a
 * server serving, and is one running? If the answer is serving but not
 * running, it schedules the same exact-alarm restart, which is the allowed
 * path for a background start. It never starts the service itself.
 *
 * It is also what recovers a server whose restart budget ran out. The
 * budget still stops a tight crash loop, but the serving record is no
 * longer cleared when it does ([NodeService.enterTerminalState]), so a
 * later check, after the pressure that killed the server has eased, brings
 * it back with a fresh budget. A retry every fifteen minutes with five
 * attempts behind it is a bounded recovery, not a loop.
 *
 * Started when a run begins serving and stopped when the user stops it, so
 * a stopped server is never revived. Enqueued once; KEEP makes a second
 * start a no-op, and the work survives a process kill because WorkManager
 * persists its own schedule.
 */
object ServerWatchdog {
    private const val TAG = "ServerWatchdog"
    private const val UNIQUE_NAME = "server-watchdog"

    /** The shortest periodic interval WorkManager allows. */
    internal const val INTERVAL_MINUTES = 15L

    /** Enqueues the periodic check, once. A no-op when it is already enqueued. */
    fun start(context: Context) {
        val request = PeriodicWorkRequestBuilder<ServerWatchdogWorker>(
            INTERVAL_MINUTES, TimeUnit.MINUTES,
        )
            .setConstraints(Constraints.Builder().build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
        Logger.i(TAG, "Watchdog enqueued, every ${INTERVAL_MINUTES}m")
    }

    /** Cancels the periodic check. A no-op when there is none. */
    fun stop(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        Logger.i(TAG, "Watchdog cancelled")
    }
}

/**
 * One check: if a server was serving and none is running, schedule a restart.
 *
 * Runs in the app's process, which WorkManager starts for it when the
 * process is gone, so the check still happens after a kill. In a fresh
 * process [NodeService.isRunning] reads false, which is the correct answer
 * there: no service is running yet. A result of success in every case,
 * because there is nothing to retry: the alarm either fires or it does
 * not, and the next check is fifteen minutes out either way.
 */
class ServerWatchdogWorker(appContext: Context, params: WorkerParameters) :
    Worker(appContext, params) {

    override fun doWork(): Result {
        if (!ServerKeepAlive.wasServing(applicationContext)) {
            return Result.success()
        }
        if (NodeService.isRunning) {
            return Result.success()
        }
        Logger.i(
            TAG,
            "Watchdog: server was serving but is not running; scheduling a restart",
        )
        ServerKeepAlive.scheduleRestart(applicationContext)
        return Result.success()
    }

    companion object {
        private const val TAG = "ServerWatchdogWorker"
    }
}
