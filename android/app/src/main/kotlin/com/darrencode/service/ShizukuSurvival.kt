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

    enum class Status { NOT_RUNNING, NO_PERMISSION, READY }

    fun status(): Status = try {
        when {
            !Shizuku.pingBinder() -> Status.NOT_RUNNING
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Status.NO_PERMISSION
            else -> Status.READY
        }
    } catch (e: Exception) { Logger.w(TAG, "Shizuku status failed", e); Status.NOT_RUNNING }

    fun statusLabel(status: Status): String = when (status) {
        Status.NOT_RUNNING -> "not running. Start Shizuku first, then return here."
        Status.NO_PERMISSION -> "running, permission needed. Tap Request Shizuku permission."
        Status.READY -> "ready"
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
            try {
                // newProcess is private in Shizuku API 13; reflection is the
                // documented community route for shell commands. Failure is
                // caught and reported, never fatal.
                val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                m.isAccessible = true
                val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
                val code = proc.waitFor()
                Logger.i(TAG, "shizuku [$code] $cmd")
                code
            } catch (e: Exception) { Logger.w(TAG, "shizuku command failed: $cmd", e); -1 }
        }
    }
}
