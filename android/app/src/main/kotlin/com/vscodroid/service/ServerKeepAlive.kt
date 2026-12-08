package com.vscodroid.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import androidx.core.net.toUri
import com.vscodroid.util.Logger

/**
 * Whether the server was serving when the process last had a say, and the
 * alarm that brings it back after the system takes the process.
 *
 * Two halves, and they are kept together because neither is useful alone.
 * The record is what stops a reboot or a swipe from resurrecting a server
 * the user asked to stop. Only a user Stop clears it; the restart budget
 * running out no longer does, because a kill loop clearing the record
 * turned a temporary failure into a permanent stop that nothing could
 * recover from. The alarm is what recovers the run the record says was alive.
 *
 * A second alarm, the heartbeat, stands beside the one-shot restart alarm.
 * The restart alarm is scheduled reactively -- on a swipe, or by a check
 * that found the server dead -- so a kill that schedules nothing (the system
 * taking the process for memory, with no swipe and no callback) leaves
 * nothing to recover it. The heartbeat is scheduled proactively, every
 * fifteen minutes while a run serves, and it re-schedules itself each time
 * it fires, so the chain outlives any single death of the process. It is
 * what replaces the WorkManager watchdog: a periodic check that lived in
 * this process, which the system could defer or never run on Samsung, and
 * which died with the process it was meant to watch. The heartbeat is owned
 * by the system, not by the app: AlarmManager holds it, and it fires even
 * when the app process is gone.
 *
 * The record is written with commit(), not apply(), for the same reason the
 * heap latch in NodeService is: the event being recorded is a kill, and the
 * kill of this process often follows the one it is reacting to. A deferred
 * write is exactly what loses that race, and a record that does not survive
 * is a restart that cannot tell a serving run from a stopped one.
 *
 * The alarm is exact, and the exactness is load-bearing rather than a
 * preference. Android 12+ refuses a foreground service start from the
 * background except in named cases, and "the app invokes an exact alarm to
 * complete an action the user requests" is one of them. An inexact alarm
 * carries no such exemption, so when the user has taken the exact-alarm
 * permission away the fallback alarm may still fire and its start may still
 * be refused; the receiver logs that refusal rather than crashing.
 *
 * That permission is not granted at install. From Android 14, an app that
 * targets 13 or higher and is not a calendar or alarm clock app gets
 * SCHEDULE_EXACT_ALARM denied by default, so on a new install the fallback
 * above is not the exceptional path, it is the only path until the user
 * grants the permission. [canScheduleExactAlarms] is therefore asked by the
 * server notification as well as by the scheduler, and
 * [exactAlarmRequestIntent] is what lets the user answer it. Without that
 * answer a swipe from Recents is unrecoverable: the restart alarm fires
 * inexactly, and its start is refused.
 *
 * A force-stop from Settings cancels the alarm and the system blocks
 * restarts after one until the user opens the app again. That is the
 * platform's decision, and this code does not fight it: a force-stop is the
 * user saying stop, and the record agrees, because [NodeService.shutdown]
 * is not what runs there. The alarm is gone, the record still says
 * serving, and the next launch starts the server as usual.
 */
object ServerKeepAlive {
    private const val TAG = "ServerKeepAlive"
    private const val PREFS_NAME = "server_keep_alive"
    private const val PREF_WAS_SERVING = "was_serving"
    private const val REQUEST_CODE_RESTART = 1
    private const val REQUEST_CODE_HEARTBEAT = 2

    /**
     * How often the heartbeat checks that a serving run is still alive.
     *
     * Fifteen minutes, the same interval the WorkManager watchdog used, and
     * outside the nine-minute window Android enforces between
     * `setExactAndAllowWhileIdle` alarms for one app, so the heartbeat is
     * delivered on schedule rather than deferred behind the restart alarm.
     */
    internal const val HEARTBEAT_INTERVAL_MS = 15 * 60 * 1000L

    /**
     * How long after a swipe from Recents the restart is due.
     *
     * Two seconds, not zero: the swipe is still settling when
     * [NodeService.onTaskRemoved] runs, and a restart asked for in the same
     * breath can land before the system has finished taking the process.
     * Short enough that the editor is back before the user has found the
     * launcher icon.
     */
    internal const val RESTART_ALARM_DELAY_MS = 2_000L

    /** Records whether a server is serving now. Written with commit(); see the class doc. */
    fun markServing(context: Context, serving: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) { putBoolean(PREF_WAS_SERVING, serving) }
    }

    /** Whether a server was serving when the record was last written. False when nothing ever wrote it. */
    fun wasServing(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_WAS_SERVING, false)

    /** The intent the restart alarm fires, aimed at [ServerRestartReceiver] by component. */
    fun restartIntent(context: Context): Intent =
        Intent(context, ServerRestartReceiver::class.java).apply {
            action = ServerRestartReceiver.ACTION_RESTART_SERVER
        }

    private fun restartPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_RESTART,
            restartIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** The intent the heartbeat alarm fires, aimed at [ServerRestartReceiver] by component. */
    fun heartbeatIntent(context: Context): Intent =
        Intent(context, ServerRestartReceiver::class.java).apply {
            action = ServerRestartReceiver.ACTION_HEARTBEAT
        }

    private fun heartbeatPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_HEARTBEAT,
            heartbeatIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Schedules the restart [RESTART_ALARM_DELAY_MS] from now.
     *
     * Exact while the permission holds, inexact when it does not. The
     * permission is checked rather than assumed, because the user can take
     * exact alarms away in Settings, and on Android 12+ asking for one
     * without it throws. `canScheduleExactAlarms` is an API 31 call, so
     * below that the answer is taken as yes: exact alarms needed no
     * permission there.
     *
     * On Android 14+ that answer is no until the user grants it, even on a
     * fresh install; see the class doc. The notification offers the route.
     */
    fun scheduleRestart(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        scheduleAlarm(
            alarmManager,
            restartPendingIntent(context),
            SystemClock.elapsedRealtime() + RESTART_ALARM_DELAY_MS,
            "Restart scheduled in ${RESTART_ALARM_DELAY_MS}ms",
            "Could not schedule the restart at all",
        )
    }

    /**
     * Schedules the heartbeat [HEARTBEAT_INTERVAL_MS] from now.
     *
     * The standing check that replaces the WorkManager watchdog. It is
     * scheduled when a run starts serving and re-scheduled every time it
     * fires, so the chain is unbroken for as long as the record says a
     * server should exist. The receiver that answers it restarts a dead
     * server and re-arms the next heartbeat; a Stop cancels it, so a
     * stopped server is never revived. Same exact/inexact fallback as
     * [scheduleRestart]: an inexact heartbeat still fires, and its start
     * may still be refused, which the receiver logs rather than crashing
     * over.
     */
    fun scheduleHeartbeat(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        scheduleAlarm(
            alarmManager,
            heartbeatPendingIntent(context),
            SystemClock.elapsedRealtime() + HEARTBEAT_INTERVAL_MS,
            "Heartbeat scheduled in ${HEARTBEAT_INTERVAL_MS}ms",
            "Could not schedule the heartbeat at all",
        )
    }

    /**
     * One alarm, exact while the permission holds and inexact when it does
     * not, so the restart and the heartbeat schedule the same way and a
     * change to the fallback reaches both. The [label] is what is logged
     * on success; the [failureLabel] what is logged when even the inexact
     * fallback cannot be scheduled.
     */
    private fun scheduleAlarm(
        alarmManager: AlarmManager,
        pending: PendingIntent,
        triggerAt: Long,
        label: String,
        failureLabel: String,
    ) {
        try {
            if (canScheduleExactAlarms(alarmManager)) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending,
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending,
                )
            }
            Logger.i(TAG, label)
        } catch (e: SecurityException) {
            // The permission went away between the check and the call.
            Logger.w(TAG, "Exact alarm refused; falling back to an inexact one", e)
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending,
                )
            } catch (fallback: Exception) {
                Logger.e(TAG, failureLabel, fallback)
            }
        }
    }

    /** Cancels a restart that was scheduled and has not fired. A no-op when there is none. */
    fun cancelRestart(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(restartPendingIntent(context))
    }

    /** Cancels a heartbeat that was scheduled and has not fired. A no-op when there is none. */
    fun cancelHeartbeat(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(heartbeatPendingIntent(context))
    }

    private fun canScheduleExactAlarms(alarmManager: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    /**
     * Whether this app may schedule exact alarms at all right now.
     *
     * The same question [scheduleRestart] asks before choosing between an
     * exact and an inexact alarm, exposed because a second caller has the
     * same stake in the answer: an exact alarm is one of the cases in which
     * Android 12+ lets a background receiver start the service again, and an
     * inexact one is not, so a user without this permission cannot rely on
     * either the swipe recovery or the heartbeat. The notification offers the
     * request when this says false.
     *
     * An unreachable AlarmManager answers false, which is the safe way round:
     * offer a permission that may already be held rather than promise a
     * protection the app does not have.
     */
    fun canScheduleExactAlarms(context: Context): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return canScheduleExactAlarms(alarmManager)
    }

    /**
     * The system screen that asks the user to let this app schedule exact
     * alarms, aimed at this package, or null below the version that has it.
     *
     * Needs no permission of its own, and the answer is the user's. The
     * platform documents this intent as the way to request the permission
     * once `canScheduleExactAlarms` comes back false; on Android 12 the
     * permission is granted as an app-op and this opens the same toggle.
     *
     * Null below API 31 because both the action and the permission arrived
     * with Android 12, and neither is needed there: [canScheduleExactAlarms]
     * answers yes unconditionally below 31, so the caller has already been
     * told there is nothing to request. The null is returned rather than the
     * call being suppressed, which is what lint's InlinedApi asks for: a
     * constant introduced in 31 is inlined into the class file and would
     * reach this branch on a device that has no handler for it.
     */
    fun exactAlarmRequestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = "package:${context.packageName}".toUri()
        }
    }
}
