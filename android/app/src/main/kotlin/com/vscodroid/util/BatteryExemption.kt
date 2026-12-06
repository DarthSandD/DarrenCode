package com.vscodroid.util

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

private const val TAG_BATTERY = "BatteryExemption"

/**
 * Whether Android and the OEM battery manager are free to stop this app's server.
 *
 * A foreground service is not enough on the phones this app is used on. Doze
 * suspends the whole process when the screen has been off long enough, and the
 * OEM power managers layered on top of it (Samsung's sleeping apps, Xiaomi's
 * autostart and battery saver, Oppo and Vivo equivalents) kill a foreground
 * service outright unless the app is on their allow list. Both are gated on the
 * same battery-optimisation exemption, and that is the one thing an app can ask
 * for that changes it. The foreground service and the 5-restart watchdog in
 * `NodeService` then do what they are for: the service survives, and a process
 * that is reclaimed anyway comes back.
 *
 * The check is on the platform's own answer rather than a stored flag. A user
 * who revokes the exemption in Settings later takes it away from under a cached
 * Boolean, and the prompt would then never return.
 */
internal object BatteryExemption {

    /** True when the process is exempt from Doze and the OEM's battery manager. */
    @SuppressLint("BatteryLife")
    fun isExempt(context: Context): Boolean {
        // Below API 23 there is no exemption to hold and no Doze to escape: the
        // app was not killed on that basis, and the permission does not exist.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return power.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Opens the system page that grants the exemption, or the app's own settings
     * page on a build that will not answer the first intent.
     *
     * The vendor-specific `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` dialog is what
     * this asks for first. Several OEM builds rewrite or refuse it, and the app's
     * settings page always exists, so the fallback is not decoration: without it
     * the button does nothing on exactly the phones where the exemption matters
     * most.
     *
     * `@SuppressLint("BatteryLife")` is for the Play lint rule that wants this
     * intent behind an explanation. [BatteryExemptionDialog] supplies one: the
     * user sees why before the system page opens, which is what the rule is
     * asking for.
     *
     * Returns false when nothing could be opened, so the caller can say so
     * rather than leaving the button looking broken.
     */
    @SuppressLint("BatteryLife")
    fun requestExemption(context: Context): Boolean {
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (tryStart(context, ask)) return true
        val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (tryStart(context, page)) return true
        Logger.w(TAG_BATTERY, "No settings screen accepts the battery exemption request")
        return false
    }

    private fun tryStart(context: Context, intent: Intent): Boolean = try {
        // A new task because this is reached from an Activity that may be going
        // away, and a settings screen started into a dead task shows nothing.
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        Logger.i(TAG_BATTERY, "No app handles ${intent.action}")
        false
    } catch (e: SecurityException) {
        // Some OEM builds declare the handler and then refuse the call.
        Logger.i(TAG_BATTERY, "Refused ${intent.action}: ${e.message}")
        false
    }
}
