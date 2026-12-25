package com.darrencode.service

import android.content.Context
import android.content.pm.PackageManager
import com.darrencode.util.Logger
import rikka.shizuku.Shizuku

/**
 * Optional Shizuku survival boost. Without Shizuku the app works exactly as
 * before; with it (user-started Shizuku, user-granted permission) we run the
 * same shell commands an ADB user would, to stop Android's phantom-process
 * monitor killing agent/terminal children. No root, no silent grant: Shizuku
 * itself must be started by the user (wireless debugging / ADB) and permission
 * is granted in Shizuku's own dialog. Settings survive reboot only until the
 * system resets them; re-apply from the survival screen after reboot.
 */
object ShizukuSurvival {
    private const val TAG = "ShizukuSurvival"
    const val REQUEST_CODE = 4101

    enum class Status { NOT_RUNNING, NO_PERMISSION, READY, DETECTION_FAILED }

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** What Darren sees at the top of Background survival. Pairing itself is
     * between the Shizuku app and Android wireless debugging; DarrenCode can
     * only observe the result: binder alive means Shizuku paired and started. */
    enum class PairingState { SHIZUKU_NOT_INSTALLED, NOT_PAIRED, PAIRING_NEEDED, PAIRED_PERMISSION_NEEDED, PAIRED_READY }

    fun pairingState(installed: Boolean, status: Status, setupStarted: Boolean): PairingState = when {
        !installed -> PairingState.SHIZUKU_NOT_INSTALLED
        status == Status.READY -> PairingState.PAIRED_READY
        status == Status.NO_PERMISSION -> PairingState.PAIRED_PERMISSION_NEEDED
        status == Status.DETECTION_FAILED -> PairingState.PAIRING_NEEDED
        setupStarted -> PairingState.PAIRING_NEEDED
        else -> PairingState.NOT_PAIRED
    }

    fun pairingLabel(state: PairingState): String = when (state) {
        PairingState.SHIZUKU_NOT_INSTALLED -> "Not paired: Shizuku app is not installed"
        PairingState.NOT_PAIRED -> "Not paired"
        PairingState.PAIRING_NEEDED -> "Pairing needed: finish the steps below, this screen updates by itself"
        PairingState.PAIRED_PERMISSION_NEEDED -> "Paired: Shizuku is running, permission needed"
        PairingState.PAIRED_READY -> "Paired and ready"
    }

    /**
     * One step of the Open Developer Options chain. The old button fired the
     * development-settings action and silently fell through to the main
     * Settings screen when it failed, which on a phone where Developer
     * Options was not enabled yet looked like the button did nothing at
     * all. The chain now checks whether Developer Options is enabled
     * first, tries the direct screen and the Settings app's own component,
     * and every landing that is not Developer Options itself says so.
     */
    enum class DeveloperOptionsStep {
        /** Developer Options not enabled: About phone, tap Build number. */
        ABOUT_PHONE,
        /** The public action for the Developer Options screen. */
        DEVELOPMENT_SETTINGS,
        /** The Settings app's own Developer Options component (Samsung). */
        DEVELOPMENT_COMPONENT,
        /** Main Settings, with guidance: near the bottom. */
        SETTINGS_HOME,
    }

    fun developerOptionsPlan(developerOptionsEnabled: Boolean): List<DeveloperOptionsStep> =
        if (!developerOptionsEnabled) listOf(DeveloperOptionsStep.ABOUT_PHONE)
        else listOf(
            DeveloperOptionsStep.DEVELOPMENT_SETTINGS,
            DeveloperOptionsStep.DEVELOPMENT_COMPONENT,
            DeveloperOptionsStep.SETTINGS_HOME,
        )

    /** Settings screens to try, in order, for the one-tap setup button. */
    fun developerOptionsActions(): List<String> = listOf(
        "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
        "android.settings.SETTINGS",
    )

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true
    } catch (_: Exception) { false }

    /** One live detection snapshot. Never cached: every call re-pings the
     * binder and re-checks permission, so a stale Ready cannot survive
     * binder death and a missing permission cannot read as not running. */
    data class Detection(
        val installed: Boolean, val binderAlive: Boolean,
        val permissionGranted: Boolean, val version: Int?,
        val status: Status, val error: String?, val checkedAt: Long,
    )

    fun classify(installed: Boolean, binderAlive: Boolean, permissionGranted: Boolean, error: String?): Status = when {
        error != null -> Status.DETECTION_FAILED
        !binderAlive -> Status.NOT_RUNNING
        !permissionGranted -> Status.NO_PERMISSION
        else -> Status.READY
    }

    fun detect(context: Context): Detection {
        val installed = isInstalled(context)
        var binder = false; var permission = false; var version: Int? = null; var error: String? = null
        try {
            binder = Shizuku.pingBinder()
            if (binder) {
                permission = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                version = try { Shizuku.getVersion() } catch (_: Exception) { null }
            }
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message ?: "unknown"}"
            Logger.w(TAG, "Shizuku detection failed", e)
        }
        return Detection(installed, binder, permission, version,
            classify(installed, binder, permission, error), error, System.currentTimeMillis())
    }

    fun status(): Status = try {
        when {
            !Shizuku.pingBinder() -> Status.NOT_RUNNING
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Status.NO_PERMISSION
            else -> Status.READY
        }
    } catch (e: Exception) { Logger.w(TAG, "Shizuku status failed", e); Status.DETECTION_FAILED }

    fun statusLabel(status: Status): String = when (status) {
        Status.NOT_RUNNING -> "not running. Start Shizuku first, then return here."
        Status.NO_PERMISSION -> "running, permission needed. Tap Request Shizuku permission."
        Status.READY -> "ready"
        Status.DETECTION_FAILED -> "detection failed. Tap Refresh; diagnostics below show the exact error."
    }

    fun requestPermission() { try { Shizuku.requestPermission(REQUEST_CODE) } catch (e: Exception) { Logger.w(TAG, "requestPermission failed", e) } }

    /** Pure command list, unit-tested. Package name is our own, never user input. */
    fun commands(packageName: String): List<String> = listOf(
        "settings put global settings_enable_monitor_phantom_procs false",
        "/system/bin/device_config put activity_manager max_phantom_processes 2147483647",
        "dumpsys deviceidle whitelist +$packageName",
        "cmd appops set $packageName RUN_IN_BACKGROUND allow",
        "cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow",
        "cmd appops set $packageName START_FOREGROUND allow",
    )

    fun adbFallback(packageName: String): String =
        commands(packageName).joinToString("\n") { "adb shell $it" }

    /** Runs commands via Shizuku shell. Returns per-command exit codes, empty if not ready. */
    fun apply(context: Context): List<Int> {
        if (status() != Status.READY) return emptyList()
        return commands(context.packageName).map { cmd ->
            val code = runShell(cmd)?.first ?: -1
            Logger.i(TAG, "shizuku [$code] $cmd")
            code
        }
    }

    /** One read-only shell command's stdout, or null when Shizuku is not
     * ready or the command failed. Used by the boost-lost probe. */
    fun shell(command: String): String? {
        if (status() != Status.READY) return null
        return runShell(command)?.second
    }

    /** Exit code to stdout, or null on failure. Output is drained before
     * waiting so a chatty command cannot deadlock on a full pipe. */
    private fun runShell(cmd: String): Pair<Int, String>? = try {
        // newProcess is private in Shizuku API 13; reflection is the
        // documented community route for shell commands. Failure is
        // caught and reported, never fatal.
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor() to out
    } catch (e: Exception) { Logger.w(TAG, "shizuku command failed: $cmd", e); null }
}
