package com.darrencode

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.darrencode.service.BatteryExemption
import com.darrencode.service.BoostProbe
import com.darrencode.service.NodeService
import com.darrencode.service.PairingCodeParser
import com.darrencode.service.PhantomBudget
import com.darrencode.service.SamsungNeverSleeping
import com.darrencode.service.ServerKeepAlive
import com.darrencode.service.ShizukuSurvival
import com.darrencode.service.SurvivalFlow
import com.darrencode.service.WirelessAdb
import com.darrencode.util.AppNotices
import com.darrencode.util.drawBehindSystemBars
import com.darrencode.util.padForSystemBars
import com.google.android.material.appbar.MaterialToolbar
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * Minimal Background Survival: one status line, one primary button that
 * does the next correct step, one compact pairing row, three small links.
 * No wizard. State -> next step lives in [SurvivalFlow] and is unit-tested.
 *
 * Routes in, all persistent: gear (Manage) menu, bottom-left status bar
 * indicator, Settings search, command palette, About dialog.
 */
@SuppressLint("SetTextI18n") // status values are state names/codes
class SurvivalActivity : AppCompatActivity() {
    private companion object {
        const val KEY_ADB_PAIRED = "adbPaired"
        const val KEY_ADB_FAILED = "adbFailed"
        const val KEY_BOOST_APPLIED = "boostApplied"
    }

    private lateinit var statusText: TextView
    private lateinit var reasonText: TextView
    private lateinit var resultText: TextView
    private lateinit var primaryButton: Button
    private lateinit var pairingRow: View
    private var decision: SurvivalFlow.Decision? = null
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 2000) }
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }

    @Volatile private var pairingHost: String? = null
    @Volatile private var pairingPort: Int = 0
    @Volatile private var boostLost: Boolean = false
    @Volatile private var probingBoost: Boolean = false
    private var lastBoostProbeAt: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        drawBehindSystemBars()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_survival)
        findViewById<View>(R.id.survivalRoot).padForSystemBars()
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        statusText = findViewById(R.id.statusText)
        reasonText = findViewById(R.id.reasonText)
        resultText = findViewById(R.id.resultText)
        primaryButton = findViewById(R.id.primaryButton)
        pairingRow = findViewById(R.id.pairingRow)
        primaryButton.setOnClickListener { onPrimary() }
        findViewById<Button>(R.id.adbPairButton).setOnClickListener { pairAdb() }
        findViewById<Button>(R.id.pasteCodeButton).setOnClickListener { pasteCode() }
        findViewById<Button>(R.id.devOptionsLink).setOnClickListener { openDeveloperOptions() }
        findViewById<Button>(R.id.shizukuLink).setOnClickListener { openShizuku() }
        findViewById<Button>(R.id.batteryLink).setOnClickListener { requestBattery() }
        findViewById<Button>(R.id.samsungLink).apply {
            visibility = if (SamsungNeverSleeping.isSamsung(Build.MANUFACTURER)) {
                View.VISIBLE
            } else View.GONE
            setOnClickListener { openNeverSleeping() }
        }
        discoverPairingService()
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        try { Shizuku.addBinderReceivedListenerSticky(binderReceived) } catch (_: Exception) {}
        try { Shizuku.addBinderDeadListener(binderDead) } catch (_: Exception) {}
        refresh()
    }

    override fun onResume() {
        super.onResume(); refresh()
        handler.removeCallbacks(poll); handler.postDelayed(poll, 2000)
    }

    override fun onPause() { handler.removeCallbacks(poll); super.onPause() }

    override fun onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(permListener) } catch (_: Exception) {}
        try { Shizuku.removeBinderReceivedListener(binderReceived) } catch (_: Exception) {}
        try { Shizuku.removeBinderDeadListener(binderDead) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences("survival", MODE_PRIVATE)
    private fun toast(res: Int) = AppNotices.showNotice(this, res)

    private fun refresh() {
        if (!::statusText.isInitialized) return
        val d = SurvivalFlow.decide(SurvivalFlow.State(
            boostApplied = prefs().getBoolean(KEY_BOOST_APPLIED, false),
            batteryExempt = BatteryExemption.isExempt(this),
            adbPaired = prefs().getBoolean(KEY_ADB_PAIRED, false),
            adbConnected = WirelessAdb.isConnected(),
            pairingEndpointFound = pairingHost != null && pairingPort > 0,
            shizukuStatus = ShizukuSurvival.detect(this).status,
            phantomCount = PhantomBudget.countOwnDescendants(),
            boostLost = boostLost,
            serverDead = ServerKeepAlive.wasServing(this) && !NodeService.isRunning,
        ))
        decision = d
        statusText.text = getString(
            if (d.protected) R.string.survival_protected else R.string.survival_not_protected)
        reasonText.text = d.reason
        primaryButton.text = d.primaryLabel
        primaryButton.isEnabled = d.primary != SurvivalFlow.PrimaryAction.DONE
        // Pairing row only while pairing is the missing step.
        pairingRow.visibility = if (
            d.primary == SurvivalFlow.PrimaryAction.ENTER_PAIRING_CODE ||
            d.primary == SurvivalFlow.PrimaryAction.OPEN_DEVELOPER_OPTIONS
        ) View.VISIBLE else View.GONE
        maybeProbeBoost()
    }

    /**
     * Throttled boost-lost probe: while the saved flag says the boost is
     * applied, read the values back through whichever shell channel is
     * already up (connected wireless ADB first, then Shizuku). A reset
     * verdict clears the flag so the primary button becomes the existing
     * one-tap re-apply; unknown changes nothing.
     */
    private fun maybeProbeBoost() {
        if (!prefs().getBoolean(KEY_BOOST_APPLIED, false) || probingBoost) return
        val now = System.currentTimeMillis()
        if (now - lastBoostProbeAt < 60_000L) return
        val viaAdb = WirelessAdb.isConnected()
        if (!viaAdb && ShizukuSurvival.status() != ShizukuSurvival.Status.READY) return
        lastBoostProbeAt = now
        probingBoost = true
        thread {
            val shell: (String) -> String? = if (viaAdb) {
                { cmd -> WirelessAdb.shell(this@SurvivalActivity, cmd) }
            } else {
                { cmd -> ShizukuSurvival.shell(cmd) }
            }
            val verdict = BoostProbe.parse(
                shell(BoostProbe.MONITOR_COMMAND),
                shell(BoostProbe.MAX_COMMAND),
            )
            if (verdict == BoostProbe.Verdict.LOST) {
                prefs().edit { putBoolean(KEY_BOOST_APPLIED, false) }
                boostLost = true
            } else if (verdict == BoostProbe.Verdict.APPLIED) {
                boostLost = false
            }
            probingBoost = false
            runOnUiThread { refresh() }
        }
    }

    private fun onPrimary() {
        when (decision?.primary) {
            SurvivalFlow.PrimaryAction.DONE, null -> refresh()
            SurvivalFlow.PrimaryAction.REQUEST_BATTERY -> requestBattery()
            SurvivalFlow.PrimaryAction.CONNECT_APPLY_ADB -> connectApplyAdb()
            SurvivalFlow.PrimaryAction.ENTER_PAIRING_CODE -> pairAdb()
            SurvivalFlow.PrimaryAction.APPLY_SHIZUKU -> applyShizuku()
            SurvivalFlow.PrimaryAction.REQUEST_SHIZUKU_PERMISSION -> {
                ShizukuSurvival.requestPermission(); refresh()
            }
            SurvivalFlow.PrimaryAction.OPEN_DEVELOPER_OPTIONS -> openDeveloperOptions()
            SurvivalFlow.PrimaryAction.REVIVE_SERVER -> reviveServer()
        }
    }

    /**
     * Revive through the same start every other path uses: a foreground
     * service start of [NodeService], which serves again in place when the
     * service survived in its terminal state and starts fresh when it did
     * not. No parallel restart mechanism.
     */
    private fun reviveServer() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, NodeService::class.java))
            resultText.text = getString(R.string.survival_revive_started)
        } catch (_: Exception) {
            toast(R.string.survival_revive_failed)
            resultText.text = getString(R.string.survival_revive_failed)
        }
        refresh()
    }

    /**
     * Samsung "Never sleeping apps" list via Samsung's official deep link,
     * then battery settings, then this app's settings page. A fallback
     * landing is announced with where to tap; total failure is a toast and
     * a result line, never silence.
     */
    private fun openNeverSleeping() {
        for (step in SamsungNeverSleeping.plan()) {
            val intent = when (step) {
                SamsungNeverSleeping.Step.SAMSUNG_LIST -> Intent(SamsungNeverSleeping.ACTION)
                    .setPackage(SamsungNeverSleeping.PACKAGE)
                    .putExtra(
                        SamsungNeverSleeping.EXTRA_ACTIVITY_TYPE,
                        SamsungNeverSleeping.ACTIVITY_TYPE_NEVER_SLEEPING,
                    )
                SamsungNeverSleeping.Step.BATTERY_SETTINGS ->
                    BatteryExemption.settingsIntent(this)
                SamsungNeverSleeping.Step.APP_SETTINGS ->
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData("package:$packageName".toUri())
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) == null) continue
            try {
                startActivity(intent)
                if (step != SamsungNeverSleeping.Step.SAMSUNG_LIST) {
                    toast(R.string.survival_samsung_fallback)
                }
                refresh(); return
            } catch (_: ActivityNotFoundException) { /* next step */ }
            catch (_: Exception) { /* next step */ }
        }
        toast(R.string.survival_samsung_failed)
        resultText.text = getString(R.string.survival_samsung_failed)
        refresh()
    }

    private fun requestBattery() {
        if (!BatteryExemption.requestExemption(this)) {
            toast(R.string.survival_battery_failed)
            resultText.text = getString(R.string.survival_battery_failed)
        }
        refresh()
    }

    private fun applyShizuku() {
        thread {
            val codes = ShizukuSurvival.apply(this@SurvivalActivity)
            val ok = codes.isNotEmpty() && codes.all { it == 0 }
            if (ok) { prefs().edit { putBoolean(KEY_BOOST_APPLIED, true) }; boostLost = false }
            runOnUiThread { resultText.text = applyResult(codes); refresh() }
        }
    }

    /**
     * Open Developer Options, saying plainly where Darren landed. Chain:
     * not enabled -> About phone (Build number); else public action, then
     * the Settings app's own component (Samsung), then main Settings with
     * guidance. Total failure is a toast, never silence.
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
                        "com.android.settings",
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
                                runOnUiThread { refresh() }
                            }
                        })
                    }
                })
        } catch (_: Exception) { /* pairing row reports the failure on tap */ }
    }

    private fun pasteCode() {
        val clip = getSystemService(ClipboardManager::class.java)
            ?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val code = clip?.let { PairingCodeParser.extractCode(it) }
        if (code == null) { toast(R.string.survival_paste_no_code); return }
        findViewById<EditText>(R.id.adbCodeInput).setText(code)
    }

    /** Pair, then connect and apply automatically: no second tap. */
    private fun pairAdb() {
        val code = findViewById<EditText>(R.id.adbCodeInput).text.toString().trim()
        val host = pairingHost; val port = pairingPort
        if (code.length != 6 || host == null || port <= 0) {
            resultText.text = getString(R.string.survival_adb_pair_failed)
            toast(R.string.survival_adb_pair_failed)
            refresh(); return
        }
        thread {
            val ok = WirelessAdb.pair(this@SurvivalActivity, host, port, code)
            prefs().edit { putBoolean(KEY_ADB_PAIRED, ok); putBoolean(KEY_ADB_FAILED, !ok) }
            runOnUiThread {
                if (ok) connectApplyAdb()
                else {
                    resultText.text = getString(R.string.survival_adb_pair_failed)
                    refresh()
                }
            }
        }
    }

    private fun connectApplyAdb() {
        thread {
            val connected = WirelessAdb.connect(this@SurvivalActivity)
            val codes = if (connected) WirelessAdb.applyBoost(this@SurvivalActivity) else emptyList()
            val ok = connected && codes.isNotEmpty() && codes.all { it == 0 }
            prefs().edit {
                putBoolean(KEY_ADB_FAILED, !connected)
                if (ok) { putBoolean(KEY_BOOST_APPLIED, true); boostLost = false }
            }
            runOnUiThread {
                resultText.text = if (connected) applyResult(codes)
                    else getString(R.string.survival_adb_connect_failed)
                refresh()
            }
        }
    }

    private fun applyResult(codes: List<Int>): String {
        if (codes.isEmpty()) return "Background boost was not applied. Check the status above and tap the main button again."
        val labels = listOf(
            "Phantom-process monitor", "Phantom-process limit", "Battery whitelist",
            "Run in background", "Run any in background", "Start foreground",
        )
        return codes.mapIndexed { i, code ->
            "${labels.getOrElse(i) { "Command ${i + 1}" }}: ${if (code == 0) "done" else "failed ($code)"}"
        }.joinToString("\n")
    }
}
