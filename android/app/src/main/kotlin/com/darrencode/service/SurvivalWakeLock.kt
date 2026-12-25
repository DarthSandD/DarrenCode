package com.darrencode.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.darrencode.util.Logger

/**
 * Partial wake lock scoped to active work (see [WakeLockScope]). A
 * foreground service raises process priority but Doze can still freeze CPU
 * work screen-off; this keeps Node/agent/terminal children running while
 * they exist, and lets go after an idle stretch with no child beyond the
 * server so an idle editor does not hold the CPU all night. The NodeService
 * heartbeat calls [renewIfActive] every minute: it re-acquires if the
 * system dropped the lock, and releases once idle past the scope window.
 * Released on Stop/destroy. Battery cost is real and stated in
 * docs/SURVIVAL.md. WAKE_LOCK already merged via WorkManager and recorded
 * in permission claims.
 */
object SurvivalWakeLock {
    private const val TAG = "SurvivalWakeLock"
    @Volatile private var lock: PowerManager.WakeLock? = null
    @Volatile private var lastActiveAtMs: Long = 0L

    @SuppressLint("WakelockTimeout") // scoped by WakeLockScope + heartbeat renew; a fixed timeout would freeze long agent runs
    @Synchronized fun acquire(context: Context, activeWork: Boolean = true) {
        if (activeWork) lastActiveAtMs = SystemClock.elapsedRealtime()
        try {
            if (lock?.isHeld == true) return
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarrenCode:serving").apply {
                setReferenceCounted(false); acquire()
            }
            Logger.i(TAG, "Wake lock acquired")
        } catch (e: Exception) { Logger.w(TAG, "Wake lock acquire failed", e) }
    }

    /**
     * Heartbeat self-heal. Active work stamps the clock and ensures the
     * lock is really held (re-acquiring if the system dropped it); idle
     * past [WakeLockScope.IDLE_RELEASE_MS] releases it. Never releases
     * while work is active, so a long agent run is not frozen mid-flight.
     */
    @Synchronized fun renewIfActive(context: Context, activeWork: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (activeWork) lastActiveAtMs = now
        if (WakeLockScope.shouldHold(activeWork, lastActiveAtMs, now)) {
            if (lock?.isHeld != true) acquire(context, activeWork = false)
        } else if (lock?.isHeld == true) {
            Logger.i(TAG, "Wake lock released: idle with no active work")
            release()
        }
    }

    @Synchronized fun release() {
        try { if (lock?.isHeld == true) lock?.release(); Logger.i(TAG, "Wake lock released") }
        catch (e: Exception) { Logger.w(TAG, "Wake lock release failed", e) }
        lock = null
    }

    fun isHeld(): Boolean = lock?.isHeld == true
}
