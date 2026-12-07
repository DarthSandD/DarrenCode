package com.vscodroid.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.vscodroid.util.Logger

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
 * Samsung: the heartbeat is an alarm held by the system, and it fires even
 * when the app process is gone, even in Doze.
 *
 * Exact while SCHEDULE_EXACT_ALARM is granted, inexact when it is not, and
 * from Android 14 it is denied at install for an app like this one. The
 * difference is not the firing, it is whether the start that follows is
 * allowed: only an exact alarm is one of the cases in which Android 12+
 * lets this receiver start the service. On a fresh install the heartbeat
 * still runs and still finds a dead server, and its start may be refused
 * until the user grants the permission from the notification.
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
            action != Intent.ACTION_USER_PRESENT
        ) {
            return
        }
        if (!ServerKeepAlive.wasServing(context)) {
            Logger.i(TAG, "Server was not serving; nothing to restart for $action")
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
            try {
                ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
            } catch (e: Exception) {
                Logger.e(TAG, "Foreground service start refused after heartbeat", e)
            }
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
        try {
            ContextCompat.startForegroundService(context, Intent(context, NodeService::class.java))
        } catch (e: Exception) {
            Logger.e(TAG, "Foreground service start refused after $action", e)
        }
    }

    companion object {
        /** The action the restart alarm fires. Aimed by component, never by filter. */
        const val ACTION_RESTART_SERVER = "com.vscodroid.action.RESTART_SERVER"
        /** The action the heartbeat alarm fires. Aimed by component, never by filter. */
        const val ACTION_HEARTBEAT = "com.vscodroid.action.SERVER_HEARTBEAT"
        private const val TAG = "ServerRestartReceiver"
    }
}
