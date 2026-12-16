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
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        status = TextView(this).apply { textSize = 15f }
        col.addView(status)
        col.addView(Button(this).apply { text = getString(R.string.survival_request_shizuku); setOnClickListener { ShizukuSurvival.requestPermission() } })
        col.addView(Button(this).apply {
            text = getString(R.string.survival_apply_shizuku)
            setOnClickListener { thread { val codes = ShizukuSurvival.apply(this@SurvivalActivity); runOnUiThread { status.text = getString(R.string.survival_applied, codes.toString()) + System.lineSeparator() + statusText() } } }
        })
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
    private fun statusText() = "Wake lock held: ${SurvivalWakeLock.isHeld()}\nBattery unrestricted: ${BatteryExemption.isExempt(this)}\nShizuku: ${ShizukuSurvival.status()}"
    private fun refresh() { if (::status.isInitialized) status.text = statusText() }
}
