package com.darrencode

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
class SurvivalActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        status = TextView(this).apply { textSize = 15f }
        col.addView(status)
        col.addView(Button(this).apply { text = "Request Shizuku permission"; setOnClickListener { ShizukuSurvival.requestPermission() } })
        col.addView(Button(this).apply {
            text = "Apply Shizuku survival boost"
            setOnClickListener { thread { val codes = ShizukuSurvival.apply(this@SurvivalActivity); runOnUiThread { status.text = "Applied, exit codes: $codes\n\n" + statusText() } } }
        })
        col.addView(Button(this).apply { text = "Allow unrestricted battery"; setOnClickListener { BatteryExemption.requestExemption(this@SurvivalActivity) } })
        col.addView(TextView(this).apply {
            textSize = 13f
            text = "\nOEM steps (general Android 16+): set DarrenCode battery to Unrestricted, allow autostart / background activity, remove from sleeping apps, lock it in Recents. Samsung: Never sleeping apps. Xiaomi: Autostart + No restrictions. Oppo/Vivo: Allow background activity + autostart. Pixel: Unrestricted battery.\n\nDeveloper Options alternative: enable \u201cDisable child process restrictions\u201d.\n\nADB fallback (no Shizuku):\n" + ShizukuSurvival.adbFallback(packageName) + "\n\nHonest limit: without root/system app nothing is invisible to Android kill. This stack makes kills rare and recovery automatic."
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
