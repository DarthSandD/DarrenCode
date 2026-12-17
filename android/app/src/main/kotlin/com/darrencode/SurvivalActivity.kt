package com.darrencode

import android.annotation.SuppressLint
import android.os.Bundle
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
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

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
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        refresh()
    }

    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun refresh() {
        if (!::statusText.isInitialized) return
        val ready = ShizukuSurvival.status() == ShizukuSurvival.Status.READY
        statusText.text = getString(
            R.string.survival_status_format,
            getString(R.string.survival_subtitle),
            getString(if (SurvivalWakeLock.isHeld()) R.string.survival_held else R.string.survival_not_held),
        )
        shizukuText.text = getString(
            R.string.survival_shizuku_format,
            ShizukuSurvival.statusLabel(ShizukuSurvival.status()),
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
