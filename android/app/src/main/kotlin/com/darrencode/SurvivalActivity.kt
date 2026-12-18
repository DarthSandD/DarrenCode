package com.darrencode

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import androidx.core.content.edit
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
import com.darrencode.service.PairingAccessibilityService
import com.darrencode.service.WirelessAdb
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.darrencode.util.drawBehindSystemBars
import com.darrencode.util.padForSystemBars
import com.google.android.material.appbar.MaterialToolbar
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * Background survival settings, in the app's own native design: the same
 * toolbar and cards as BackupActivity and ToolchainActivity.
 *
 * Routes in, all persistent: the bottom-left status bar indicator menu
 * ("DarrenCode: Background Survival"), Settings search "Background
 * survival" (the `darrencode.backgroundSurvival` command the bundled
 * SAF-bridge extension sends through the relay to
 * `AndroidBridge.openSurvivalSettings`), the command palette, and the
 * About dialog. The one-time setup prompt is only a first-run hint;
 * dismissing it never hides this screen.
 */
@SuppressLint("SetTextI18n") // status values are state names/codes
class SurvivalActivity : AppCompatActivity() {
    private companion object {
        const val KEY_CHILD = "childRestrictions"
        const val CHILD_ON = "on"; const val CHILD_OFF = "off"; const val CHILD_UNKNOWN = "unknown"
        const val KEY_ADB_PAIRED = "adbPaired"; const val KEY_ADB_FAILED = "adbFailed"
    }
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
        findViewById<Button>(R.id.childOnButton).setOnClickListener {
            prefs().edit { putString(KEY_CHILD, CHILD_ON) }; refresh() }
        findViewById<Button>(R.id.childOffButton).setOnClickListener {
            prefs().edit { putString(KEY_CHILD, CHILD_OFF) }; refresh() }
        findViewById<Button>(R.id.adbPairButton).setOnClickListener { pairAdb() }
        findViewById<Button>(R.id.autoPairButton).setOnClickListener { offerAutoPair() }
        findViewById<Button>(R.id.adbApplyButton).setOnClickListener { connectApplyAdb() }
        discoverPairingService()
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        try { Shizuku.addBinderReceivedListenerSticky(binderReceived) } catch (_: Exception) {}
        try { Shizuku.addBinderDeadListener(binderDead) } catch (_: Exception) {}
        refresh()
    }

    override fun onResume() { super.onResume(); refresh(); handler.removeCallbacks(poll); handler.postDelayed(poll, 2000) }
    override fun onPause() { handler.removeCallbacks(poll); super.onPause() }

    private fun prefs() = getSharedPreferences("survival", MODE_PRIVATE)

    /**
     * Open Developer Options, saying plainly where Darren landed. The old
     * version fired one action and silently fell through to main Settings
     * on failure, so on his phone the button looked dead. Now: if Developer
     * Options is not enabled, say so and open About phone (Build number);
     * else try the public action, then the Settings app's own component,
     * then main Settings with guidance. Total failure is a toast, never
     * silence.
     */
    private fun openDeveloperOptions() {
        prefs().edit { putBoolean("setupStarted", true) }
        val enabled = try {
            Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0
        } catch (_: Exception) { true }
        for (step in ShizukuSurvival.developerOptionsPlan(enabled)) {
            val intent = when (step) {
                ShizukuSurvival.DeveloperOptionsStep.ABOUT_PHONE ->
                    Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
                ShizukuSurvival.DeveloperOptionsStep.DEVELOPMENT_SETTINGS ->
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                ShizukuSurvival.DeveloperOptionsStep.DEVELOPMENT_COMPONENT ->
                    Intent().setClassName(
                        PairingAccessibilityService.SETTINGS_PACKAGE,
                        "com.android.settings.Settings\$DevelopmentSettingsActivity",
                    )
                ShizukuSurvival.DeveloperOptionsStep.SETTINGS_HOME ->
                    Intent(Settings.ACTION_SETTINGS)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) == null) continue
            try {
                startActivity(intent)
                when (step) {
                    ShizukuSurvival.DeveloperOptionsStep.ABOUT_PHONE ->
                        toast(R.string.survival_dev_options_not_enabled)
                    ShizukuSurvival.DeveloperOptionsStep.SETTINGS_HOME ->
                        toast(R.string.survival_dev_options_fallback)
                    else -> {}
                }
                refresh(); return
            } catch (_: ActivityNotFoundException) { /* next step */ }
            catch (_: Exception) { /* next step */ }
        }
        toast(R.string.survival_dev_options_failed)
        resultText.text = getString(R.string.survival_dev_options_failed)
        refresh()
    }

    private fun openShizuku() {
        prefs().edit { putBoolean("setupStarted", true) }
        if (!ShizukuSurvival.isInstalled(this)) {
            toast(R.string.survival_shizuku_not_installed); refresh(); return
        }
        val intent = packageManager.getLaunchIntentForPackage(ShizukuSurvival.SHIZUKU_PACKAGE)
        try {
            if (intent == null) throw ActivityNotFoundException("no launch intent")
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            toast(R.string.survival_shizuku_open_failed)
        }
        refresh()
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()

    /**
     * Opt-in auto-read: explain the scope first, then hand Darren to the
     * system Accessibility settings where he turns it on himself. The
     * service reads only the Settings pairing dialog, pairs, and turns
     * itself off (PairingAccessibilityService).
     */
    private fun offerAutoPair() {
        if (PairingAccessibilityService.isEnabled(this)) {
            toast(R.string.survival_auto_pair_on); openDeveloperOptions(); return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.survival_auto_pair_title)
            .setMessage(R.string.survival_auto_pair_consent)
            .setPositiveButton(R.string.survival_auto_pair_open_accessibility) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    toast(R.string.survival_dev_options_failed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
        findViewById<TextView>(R.id.diagnosticsText).text = getString(
            R.string.survival_diagnostics_format, yesNo(detection.installed), yesNo(detection.binderAlive),
            yesNo(detection.permissionGranted), detection.version?.toString() ?: getString(R.string.survival_unknown),
            DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(detection.checkedAt)),
            detection.error?.let { getString(R.string.survival_diagnostics_error, it) } ?: "")
        val ready = status == ShizukuSurvival.Status.READY
        if (ready) prefs().edit { putLong("lastReadyAt", System.currentTimeMillis()) }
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
        val child = prefs().getString(KEY_CHILD, CHILD_UNKNOWN)
        findViewById<TextView>(R.id.childText).text = getString(when (child) {
            CHILD_ON -> R.string.survival_child_on
            CHILD_OFF -> R.string.survival_child_off
            else -> R.string.survival_child_unknown
        })
        findViewById<TextView>(R.id.adbText).text = WirelessAdb.adbLabel(
            WirelessAdb.adbState(prefs().getBoolean(KEY_ADB_PAIRED, false),
                WirelessAdb.isConnected(), prefs().getBoolean(KEY_ADB_FAILED, false)))
        findViewById<TextView>(R.id.autoPairText).text = getString(
            if (PairingAccessibilityService.isEnabled(this)) R.string.survival_auto_pair_on
            else R.string.survival_auto_pair_off)
        applyButton.isEnabled = ready
        applyButton.text = getString(
            if (ready) R.string.survival_apply_shizuku else R.string.survival_apply_not_ready
        )
    }

    @Volatile private var pairingHost: String? = null
    @Volatile private var pairingPort: Int = 0

    private fun discoverPairingService() {
        try {
            val nsd = getSystemService(NsdManager::class.java) ?: return
            nsd.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD,
                object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(t: String) {}
                    override fun onDiscoveryStopped(t: String) {}
                    override fun onStartDiscoveryFailed(t: String, e: Int) {}
                    override fun onStopDiscoveryFailed(t: String, e: Int) {}
                    override fun onServiceLost(info: NsdServiceInfo) {}
                    override fun onServiceFound(info: NsdServiceInfo) {
                        nsd.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                            override fun onServiceResolved(i: NsdServiceInfo) {
                                pairingHost = i.host?.hostAddress
                                pairingPort = i.port
                            }
                        })
                    }
                })
        } catch (_: Exception) { /* manual code entry still shown; pair reports error */ }
    }

    private fun pairAdb() {
        val code = findViewById<EditText>(R.id.adbCodeInput).text.toString().trim()
        val host = pairingHost; val port = pairingPort
        thread {
            val ok = code.length == 6 && host != null && port > 0 &&
                WirelessAdb.pair(this@SurvivalActivity, host, port, code)
            prefs().edit { putBoolean(KEY_ADB_PAIRED, ok); putBoolean(KEY_ADB_FAILED, !ok) }
            runOnUiThread {
                resultText.text = getString(if (ok) R.string.survival_adb_paired_ok else R.string.survival_adb_pair_failed)
                refresh()
            }
        }
    }

    private fun connectApplyAdb() {
        thread {
            val connected = WirelessAdb.connect(this@SurvivalActivity)
            val codes = if (connected) WirelessAdb.applyBoost(this@SurvivalActivity) else emptyList()
            prefs().edit { putBoolean(KEY_ADB_FAILED, !connected) }
            runOnUiThread {
                resultText.text = if (connected) applyResult(codes)
                    else getString(R.string.survival_adb_connect_failed)
                refresh()
            }
        }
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
