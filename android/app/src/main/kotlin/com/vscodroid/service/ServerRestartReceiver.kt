package com.vscodroid.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.vscodroid.util.Logger

/**
 * Brings the server back after the process is gone: on boot, after an app
 * update, and when the restart alarm fires after a swipe from Recents.
 *
 * Starting a foreground service from a background receiver is refused on
 * Android 12+ except in named cases, and every action this receiver answers
 * is one of them: BOOT_COMPLETED and MY_PACKAGE_REPLACED are named in the
 * platform documentation, and the restart alarm is exact, which is the
 * other named case. The inexact alarm the scheduler falls back to when the
 * user has taken exact alarms away is not one, so a start refused there is
 * caught and logged rather than crashing the receiver.
 *
 * The receiver never decides on its own whether a server should exist. It
 * reads the record [ServerKeepAlive] keeps, which only the service writes:
 * set when a run starts serving, cleared when the user stops it or the
 * restart budget runs out. A boot with no serving run behind it restarts
 * nothing, and neither does an alarm that fires after a Stop.
 *
 * Declared exported in the manifest because BOOT_COMPLETED and
 * MY_PACKAGE_REPLACED arrive from the system, which is another UID, and a
 * receiver that is not exported never hears them. The exposure is bounded
 * by the two checks above: only the three known actions are answered, and
 * only when the record says a server was serving. The worst another app
 * can do by sending one of those actions is ask for a restart the service
 * would have wanted anyway.
 */
class ServerRestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != ACTION_RESTART_SERVER &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        if (!ServerKeepAlive.wasServing(context)) {
            Logger.i(TAG, "Server was not serving; nothing to restart for $action")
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
        private const val TAG = "ServerRestartReceiver"
    }
}
