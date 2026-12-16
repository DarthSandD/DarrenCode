package com.darrencode.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import com.darrencode.util.Logger

/**
 * Partial wake lock held only while serving. A foreground service raises
 * process priority but Doze can still freeze CPU work screen-off; this keeps
 * Node/agent/terminal children running. Released on Stop/destroy. Battery
 * cost is real and stated in docs/SURVIVAL.md. WAKE_LOCK already merged via
 * WorkManager and recorded in permission claims.
 */
object SurvivalWakeLock {
    private const val TAG = "SurvivalWakeLock"
    @Volatile private var lock: PowerManager.WakeLock? = null

    @SuppressLint("WakelockTimeout") // held exactly while serving, released on Stop/destroy; a timeout would freeze long agent runs
    @Synchronized fun acquire(context: Context) {
        try {
            if (lock?.isHeld == true) return
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarrenCode:serving").apply {
                setReferenceCounted(false); acquire()
            }
            Logger.i(TAG, "Wake lock acquired")
        } catch (e: Exception) { Logger.w(TAG, "Wake lock acquire failed", e) }
    }

    @Synchronized fun release() {
        try { if (lock?.isHeld == true) lock?.release(); Logger.i(TAG, "Wake lock released") }
        catch (e: Exception) { Logger.w(TAG, "Wake lock release failed", e) }
        lock = null
    }

    fun isHeld(): Boolean = lock?.isHeld == true
}
