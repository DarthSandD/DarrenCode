package com.darrencode.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import com.darrencode.util.Logger

/**
 * The SCHEDULE_EXACT_ALARM special app access, and the intent that asks for it.
 *
 * Why this exists: the restart alarm and the heartbeat are exact alarms, and
 * their exactness is load-bearing rather than a preference. Android 12+
 * lets a background receiver start a foreground service from an exact alarm,
 * and refuses the same start from an inexact one. Android 14 denies this
 * access to most newly installed apps until the user allows it, and a
 * revocation kills every pending exact alarm silently: no callback, no
 * exception at the time, just alarms that never fire again.
 *
 * Nothing here can grant the access. It is the user's answer on the system
 * Alarms and reminders page for this app (Settings, Apps, Special app
 * access, Alarms and reminders), and a refusal is a refusal: the scheduler
 * in [ServerKeepAlive] falls back to inexact alarms, and the running
 * notification card keeps offering the page. What this file owns is asking
 * correctly, and answering the one question the service asks of it.
 *
 * Deliberately NOT USE_EXACT_ALARM. That permission is granted automatically
 * and cannot be revoked, but Play policy reserves it for apps whose core
 * user-facing function requires precisely timed actions, such as an alarm
 * clock or a calendar app. A server keep-alive heartbeat is not in that
 * list, so this app asks for SCHEDULE_EXACT_ALARM and lives with the
 * answer, inexact fallback included.
 *
 * Below API 31 exact alarms needed no permission, so the answer is taken
 * as yes there, and the settings page is never offered: on those releases
 * [canScheduleExactAlarms] returns true, so no caller shows the action.
 */
object ExactAlarmPermission {
    private const val TAG = "ExactAlarmPermission"

    /**
     * Whether an exact alarm can currently be scheduled.
     *
     * False when the AlarmManager cannot be reached, which answers the
     * question the safe way: offer the settings page rather than assume it.
     */
    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    /**
     * The system Alarms and reminders page for this app.
     *
     * Firing it needs SCHEDULE_EXACT_ALARM declared in the manifest. The
     * page itself is the system's, and the answer is the user's; this
     * intent only opens it.
     */
    // Only reached when canScheduleExactAlarms() is false, which is only
    // possible on API 31+, where this action exists.
    @SuppressLint("InlinedApi")
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = "package:${context.packageName}".toUri()
        }

    /**
     * Opens the exact-alarm settings page from wherever the caller runs.
     *
     * The NEW_TASK flag is what lets a service call this at all. A refusal
     * to open it is logged, not raised: opening a settings page is a
     * convenience, and a convenience failing must not take down the caller.
     * Returns false when the page could not be opened.
     */
    fun requestExactAlarm(context: Context): Boolean = try {
        context.startActivity(requestIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        Logger.w(TAG, "Could not open the exact-alarm settings page", e)
        false
    }
}
