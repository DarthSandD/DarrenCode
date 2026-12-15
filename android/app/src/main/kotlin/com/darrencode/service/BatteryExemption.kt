package com.darrencode.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri
import com.darrencode.util.Logger

/**
 * The battery optimisation exemption, and the intents that ask for it.
 *
 * Why this exists: a foreground service keeps the process alive while the app
 * is in use, but once the device idles Doze and App Standby still apply, and
 * on Samsung devices the background limits do the same work under their own
 * name. The exemption is what tells all three to leave this app alone. It is
 * also one of the cases in which Android 12+ lets a background receiver start
 * a foreground service, so it protects the restart path as well as the run.
 *
 * Nothing here can grant the exemption. It is the user's answer to a system
 * dialog, and a refusal is a refusal: the server keeps running without it and
 * the card keeps offering it. What this file owns is asking correctly, and
 * answering the one question the service asks of it.
 *
 * Samsung's own list is outside this file's reach. There is no public intent
 * for Device care's "Never sleeping apps", so on a Samsung device the user
 * still has to add DarrenCode there by hand. The exemption here is the
 * platform half; the Samsung half is a line in the docs, not a call.
 */
object BatteryExemption {
    private const val TAG = "BatteryExemption"

    /**
     * Whether the system is already leaving this app alone.
     *
     * False when the PowerManager cannot be reached, which answers the
     * question the safe way: offer the exemption rather than assume it.
     */
    fun isExempt(context: Context): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * The system dialog that asks the user to exempt this app.
     *
     * Firing it needs REQUEST_IGNORE_BATTERY_OPTIMIZATIONS declared in the
     * manifest. The dialog itself is the system's, and the answer is the
     * user's; this intent only opens it.
     *
     * Suppressed, not ignored: Android Lint flags this call under
     * BatteryLife because the Play Store restricts this exemption to
     * narrow use cases. DarrenCode is side-loaded as a debug APK and is
     * not published on the Play Store, so that policy does not apply
     * here, and the exemption is the protection that keeps the server
     * alive while the device idles (Doze, App Standby, and Samsung's
     * background limits). Darren explicitly prioritised survival over
     * Play policy. If this app is ever published on the Play Store, this
     * suppression and the exemption must be revisited first.
     */
    @SuppressLint("BatteryLife")
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = "package:${context.packageName}".toUri()
        }

    /**
     * The system list where the user finds this app and sets it Unrestricted.
     *
     * Needs no permission, so it is the fallback when the request intent
     * cannot be used, and the route for a user who prefers the list to the
     * dialog. One tap further than the request, same answer at the end.
     */
    fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * Opens the exemption request from wherever the caller runs.
     *
     * The NEW_TASK flag is what lets a service call this at all. A refusal
     * to open it is logged, not raised: opening a settings page is a
     * convenience, and a convenience failing must not take down the caller.
     * Returns false when the request could not be opened.
     */
    fun requestExemption(context: Context): Boolean = try {
        context.startActivity(requestIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        Logger.w(TAG, "Could not open the battery optimisation request", e)
        false
    }
}
