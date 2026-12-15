package com.darrencode.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.darrencode.util.Logger

/**
 * Brings the server back after the process is gone: on boot, after an app
 * update, when the restart alarm fires after a swipe from Recents, and when
 * the heartbeat alarm fires and finds a serving run with no service behind
 * it.
 *
 * The heartbeat is the standing check. The restart alarm is scheduled
 * reactively -- a swipe, a refused start -- so a kill that schedules
 * nothing leaves nothing to recover the server until the user opens the
 * app. The heartbeat is scheduled proactively every fifteen minutes while
 * a run serves, and each firing schedules the next, so the chain outlives
 * any single death of the process. It replaces the WorkManager watchdog,
 * which lived in the app process and could be deferred or never run on
 * Samsung: the heartbeat is an exact alarm held by the system, and it
 * fires even when the app process is gone, even in Doze.
 *
 * Starting a foreground service from a background receiver is refused on
 * Android 12+ except in named cases. BOOT_COMPLETED and MY_PACKAGE_REPLACED
 * are named in the platform documentation, and the restart alarm is exact,
 * which is the other named case. The inexact alarm the scheduler falls back
 * to when the user has taken exact alarms away is not one, so a start
 * refused there is caught and logged rather than crashing the receiver.
 * USER_PRESENT is not one of the named cases, so it never starts the
 * service directly: it schedules the exact-alarm restart instead, and the
 * alarm's firing is the case that is allowed.
 *
 * The receiver never decides on its own whether a server should exist. It
 * reads the record [ServerKeepAlive] keeps, which only the service writes:
 * set when a run starts serving, cleared when the user stops it or the
 * restart budget runs out. A boot with no serving run behind it restarts
 * nothing, and neither does an alarm that fires after a Stop.
 *
 * It also answers `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`,
 * which is how a re-grant is ever heard: revoking exact alarms kills every
 * pending exact alarm silently, with no callback and no exception at the
 * time, so the chains are rebuilt here when the permission comes back.
 * That broadcast is answered from the manifest, not from a dynamic
 * registration, on purpose: a dynamic receiver only lives while the
 * registering component does, and a re-grant that arrives while the app
 * process is dead -- the exact case that matters, a serving run with no
 * process behind it -- would have nobody registered to hear it.
 *
 * Declared exported in the manifest because BOOT_COMPLETED,
 * MY_PACKAGE_REPLACED and USER_PRESENT arrive from the system, which is
 * another UID, and a receiver that is not exported never hears them. The
 * exposure is bounded by the two checks above: only the four known actions
 * are answered, and only when the record says a server was serving. The
 * worst another app can do by sending one of those actions is ask for a
 * restart the service would have wanted anyway.
 */
class ServerRestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != ACTION_RESTART_SERVER &&
            action != ACTION_HEARTBEAT &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_USER_PRESENT &&
            action != AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        ) {
            return
        }
        if (!ServerKeepAlive.wasServing(context)) {
            Logger.i(TAG, "Server was not serving; nothing to restart for $action")
            return
        }
        if (action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED) {
            // Revocation killed every pending exact alarm silently, so a
            // re-grant is the moment to rebuild the chains, and a
            // revocation is only logged here: the inexact fallback in
            // ServerKeepAlive keeps firing, and the running card shows the
            // warning and the route to Settings where the user can act.
            // Below API 31 this broadcast never arrives and exact alarms
            // need no permission, so the version guard is belt and braces.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ExactAlarmPermission.canScheduleExactAlarms(context)
            ) {
                Logger.i(TAG, "Exact alarms granted again; re-establishing the alarm chains")
                ServerKeepAlive.reestablishAlarmChains(context)
            } else {
                Logger.w(
                    TAG,
                    "Exact alarms revoked; restart and heartbeat alarms fall back " +
                        "to inexact until the user allows them again",
                )
            }
            return
        }
        if (action == ACTION_HEARTBEAT) {
            // The chain is the point, so it is re-armed first: every firing
            // schedules the next one, and a start refused below must not
            // break it. When the service is alive the receiver only re-arms;
            // when it is dead the exact alarm is one of the cases in which
            // Android 12+ lets a background receiver start a foreground
            // service, so the restart is allowed rather than refused. A
            // heartbeat after a Stop never reaches here: Stop cancels the
            // heartbeat, and the record check above turns away a leftover
            // that raced the cancel.
            ServerKeepAlive.scheduleHeartbeat(context)
            if (NodeService.isRunning) {
                return
            }
            Logger.i(TAG, "Heartbeat found a serving run with no service; restarting it")
            startServiceWithRetry(context, ACTION_HEARTBEAT)
            return
        }
        if (action == Intent.ACTION_USER_PRESENT) {
            // An unlock is not one of the cases in which Android 12+ lets a
            // background receiver start a foreground service, so this does
            // not start one. It schedules the exact-alarm restart instead,
            // which is an allowed case, and the alarm's firing starts the
            // service. Skipped when the service is already running, so an
            // unlock while serving schedules nothing.
            if (NodeService.isRunning) {
                return
            }
            Logger.i(TAG, "User unlocked while the server was serving but not running; scheduling a restart")
            ServerKeepAlive.scheduleRestart(context)
            return
        }
        Logger.i(TAG, "Restarting the server after $action")
        startServiceWithRetry(context, action ?: "restart")
    }

    /**
     * Starts the service, catching a background-start refusal with the
     * trigger that caused it and falling back to a retry alarm instead of
     * only logging the refusal.
     *
     * [ForegroundServiceStartNotAllowedException] can only be thrown on
     * API 31 and higher, where the class exists, so catching it directly
     * is safe on older releases, where the background-start restriction
     * it reports does not exist.
     *
     * The fallback is one retry through the exact restart alarm, which is
     * itself one of the cases in which Android 12+ lets a background
     * receiver start a foreground service. It is one retry, not a loop:
     * when the trigger already is the restart alarm, no further alarm is
     * scheduled, and the heartbeat chain and the next unlock are the next
     * chances. A device that stays background-restricted must not spin a
     * two-second alarm loop.
     */
    @SuppressLint("NewApi") // The exception class exists only where it can be thrown, API 31+; see above.
    private fun startServiceWithRetry(context: Context, trigger: String) {
        try {
            ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Logger.e(
                TAG,
                "Foreground service start refused after $trigger; scheduling a restart-alarm retry",
                e,
            )
            if (trigger != ACTION_RESTART_SERVER) {
                ServerKeepAlive.scheduleRestart(context)
            }
        } catch (e: Exception) {
            Logger.e(TAG, "Foreground service start failed after $trigger", e)
        }
    }

    companion object {
        /** The action the restart alarm fires. Aimed by component, never by filter. */
        const val ACTION_RESTART_SERVER = "com.darrencode.action.RESTART_SERVER"
        /** The action the heartbeat alarm fires. Aimed by component, never by filter. */
        const val ACTION_HEARTBEAT = "com.darrencode.action.SERVER_HEARTBEAT"
        private const val TAG = "ServerRestartReceiver"
    }
}
