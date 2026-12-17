package com.darrencode

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.text.DateFormat
import java.util.Date
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.darrencode.service.BatteryExemption
import com.darrencode.service.ShizukuSurvival
import com.darrencode.service.SurvivalWakeLock
import com.darrencode.util.drawBehindSystemBars
import com.darrencode.util.padForSystemBars
import com.google.android.material.appbar.MaterialToolbar
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * Background survival settings, in the app's own native design: the same
 * toolbar and cards as BackupActivity and ToolchainActivity.
 *
 * Routes in: Settings search "Background survival" (the
 * `darrencode.backgroundSurvival` command the bundled SAF-bridge extension
 * sends through the relay to `AndroidBridge.openSurvivalSettings`), the
 * About dialog, and the one-time setup prompt.
 */
@SuppressLint("SetTextI18n") // status values are state names/codes
class SurvivalActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView
    private lateinit var shizukuText: TextView
    private lateinit var batteryText: TextView
    private lateinit var applyButton: Button
    private lateinit var pairingText: TextView
    private lateinit var lastReadyText: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 2000) }
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        drawBehindSystemBars()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_survival)
        findViewById<View>(R.id.survivalRoot).padForSystemBars()
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        statusText = findViewById(R.id.statusText)
        resultText = findViewById(R.id.resultText)
        shizukuText = findViewById(R.id.shizukuText)
        batteryText = findViewById(R.id.batteryText)
        applyButton = findViewById(R.id.applyButton)
        pairingText = findViewById(R.id.pairingText)
        lastReadyText = findViewById(R.id.lastReadyText)
        findViewById<Button>(R.id.setupPairingButton).setOnClickListener { openDeveloperOptions() }
        findViewById<Button>(R.id.openShizukuButton).setOnClickListener { openShizuku() }
        findViewById<TextView>(R.id.stepsText).text = listOf(
            getString(R.string.survival_oem_steps),
            ShizukuSurvival.adbFallback(packageName),
            getString(R.string.survival_honest_limit),
        ).joinToString(System.lineSeparator())
        findViewById<Button>(R.id.requestButton).setOnClickListener {
            ShizukuSurvival.requestPermission()
        }
        applyButton.setOnClickListener {
            thread {
                val codes = ShizukuSurvival.apply(this@SurvivalActivity)
                runOnUiThread {
                    resultText.text = applyResult(codes)
                    refresh()
                }
            }
        }
        findViewById<Button>(R.id.batteryButton).setOnClickListener {
            BatteryExemption.requestExemption(this@SurvivalActivity)
        }
        findViewById<Button>(R.id.refreshButton).setOnClickListener { refresh() }
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        try { Shizuku.addBinderReceivedListenerSticky(binderReceived) } catch (_: Exception) {}
        try { Shizuku.addBinderDeadListener(binderDead) } catch (_: Exception) {}
        refresh()
    }

    override fun onResume() { super.onResume(); refresh(); handler.removeCallbacks(poll); handler.postDelayed(poll, 2000) }
    override fun onPause() { handler.removeCallbacks(poll); super.onPause() }

    private fun prefs() = getSharedPreferences("survival", MODE_PRIVATE)

    private fun openDeveloperOptions() {
        prefs().edit().putBoolean("setupStarted", true).apply()
        for (action in ShizukuSurvival.developerOptionsActions()) {
            try { startActivity(Intent(action)); refresh(); return }
            catch (_: ActivityNotFoundException) { /* try fallback */ }
            catch (_: Exception) { /* try fallback */ }
        }
        refresh()
    }

    private fun openShizuku() {
        prefs().edit().putBoolean("setupStarted", true).apply()
        val intent = packageManager.getLaunchIntentForPackage(ShizukuSurvival.SHIZUKU_PACKAGE)
        if (intent != null) { try { startActivity(intent) } catch (_: Exception) {} }
        refresh()
    }
    override fun onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        try { Shizuku.removeBinderReceivedListener(binderReceived) } catch (_: Exception) {}
        try { Shizuku.removeBinderDeadListener(binderDead) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun refresh() {
        if (!::statusText.isInitialized) return
        val detection = ShizukuSurvival.detect(this)
        val status = detection.status
        findViewById<TextView>(R.id.diagnosticsText).text =
            "Diagnostics: Shizuku app installed ${yesNo(detection.installed)}, binder alive ${yesNo(detection.binderAlive)}, " +
            "permission granted ${yesNo(detection.permissionGranted)}, Shizuku version ${detection.version?.toString() ?: "unknown"}, " +
            "last checked ${DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(detection.checkedAt))}" +
            (detection.error?.let { ", last error $it" } ?: "")
        val ready = status == ShizukuSurvival.Status.READY
        if (ready) prefs().edit().putLong("lastReadyAt", System.currentTimeMillis()).apply()
        val pairing = ShizukuSurvival.pairingState(
            detection.installed, status, prefs().getBoolean("setupStarted", false))
        pairingText.text = ShizukuSurvival.pairingLabel(pairing)
        val last = prefs().getLong("lastReadyAt", 0L)
        lastReadyText.text = if (last > 0) getString(R.string.survival_last_ready,
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(last)))
            else getString(R.string.survival_never_ready)
        statusText.text = getString(
            R.string.survival_status_format,
            getString(R.string.survival_subtitle),
            getString(if (SurvivalWakeLock.isHeld()) R.string.survival_held else R.string.survival_not_held),
        )
        shizukuText.text = getString(
            R.string.survival_shizuku_format,
            ShizukuSurvival.statusLabel(status),
        )
        batteryText.text = getString(
            R.string.survival_battery_format,
            getString(if (BatteryExemption.isExempt(this)) R.string.survival_yes else R.string.survival_no),
        )
        applyButton.isEnabled = ready
        applyButton.text = getString(
            if (ready) R.string.survival_apply_shizuku else R.string.survival_apply_not_ready
        )
    }

    private fun yesNo(v: Boolean) = if (v) "yes" else "no"

    private fun applyResult(codes: List<Int>): String {
        if (codes.isEmpty()) return "Background boost was not applied because Shizuku is not ready."
        val labels = listOf(
            "Phantom-process monitor", "Phantom-process limit", "Battery whitelist",
            "Run in background", "Run any in background", "Start foreground",
        )
        return codes.mapIndexed { i, code ->
            "${labels.getOrElse(i) { "Command ${i + 1}" }}: ${if (code == 0) "done" else "failed ($code)"}"
        }.joinToString("\n")
    }
}
