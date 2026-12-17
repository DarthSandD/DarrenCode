package com.darrencode

import android.annotation.SuppressLint
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.darrencode.service.BatteryExemption
import com.darrencode.service.ShizukuSurvival
import com.darrencode.service.SurvivalWakeLock
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/** Survival status: wake lock, battery exemption, optional Shizuku boost, OEM + ADB fallback. */
@SuppressLint("SetTextI18n") // diagnostic status screen, values are state names/codes
class SurvivalActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var applyButton: Button
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        col.addView(TextView(this).apply { text = getString(R.string.survival_title); textSize = 22f })
        col.addView(TextView(this).apply { text = getString(R.string.survival_subtitle); textSize = 14f })
        status = TextView(this).apply { textSize = 15f }
        col.addView(status)
        col.addView(Button(this).apply { text = getString(R.string.survival_request_shizuku); setOnClickListener { ShizukuSurvival.requestPermission() } })
        applyButton = Button(this).apply {
            text = getString(R.string.survival_apply_shizuku)
            setOnClickListener { thread { val codes = ShizukuSurvival.apply(this@SurvivalActivity); runOnUiThread { status.text = applyResult(codes) + System.lineSeparator() + statusText(); refresh() } } }
        }
        col.addView(applyButton)
        col.addView(Button(this).apply { text = getString(R.string.action_allow_unrestricted_battery); setOnClickListener { BatteryExemption.requestExemption(this@SurvivalActivity) } })
        col.addView(TextView(this).apply {
            textSize = 13f
            text = listOf(getString(R.string.survival_oem_steps), ShizukuSurvival.adbFallback(packageName), getString(R.string.survival_honest_limit)).joinToString(System.lineSeparator())
        })
        setContentView(ScrollView(this).apply { addView(col) })
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        refresh()
    }
    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() { try { Shizuku.removeRequestPermissionResultListener(permListener) } catch (_: Exception) {}; super.onDestroy() }
    private fun shizukuLabel() = ShizukuSurvival.statusLabel(ShizukuSurvival.status())
    private fun statusText() = "Shizuku: ${shizukuLabel()}\nWake lock: ${if (SurvivalWakeLock.isHeld()) "held" else "not held"}\nBattery unrestricted: ${if (BatteryExemption.isExempt(this)) "yes" else "no"}\nAfter reboot, open this screen and apply again. Force-stop and system kill cannot be fully prevented without root or system-app status."
    private fun applyResult(codes: List<Int>): String {
        if (codes.isEmpty()) return "Background boost was not applied because Shizuku is not ready."
        val labels = listOf("Phantom-process monitor", "Phantom-process limit", "Battery whitelist", "Run in background", "Run any in background", "Start foreground")
        return codes.mapIndexed { i, code -> "${labels.getOrElse(i) { "Command ${i + 1}" }}: ${if (code == 0) "done" else "failed ($code)"}" }.joinToString("\n")
    }
    private fun refresh() {
        if (::status.isInitialized) status.text = statusText()
        if (::applyButton.isInitialized) {
            val ready = ShizukuSurvival.status() == ShizukuSurvival.Status.READY
            applyButton.isEnabled = ready
            applyButton.text = getString(if (ready) R.string.survival_apply_shizuku else R.string.survival_apply_not_ready)
        }
    }
}
