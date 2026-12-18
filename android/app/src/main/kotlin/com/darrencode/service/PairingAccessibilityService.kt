package com.darrencode.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.darrencode.R
import androidx.core.content.edit
import com.darrencode.util.Logger
import kotlin.concurrent.thread

/**
 * Opt-in, one-pairing helper: reads the wireless-debugging pairing code
 * Android Settings is already showing on screen and pairs DarrenCode's
 * built-in wireless ADB with it, so the code never has to be memorised and
 * typed by hand.
 *
 * Scope is deliberately narrow, and the system enforces most of it:
 * - the service config names only the Settings package
 *   (res/xml/pairing_accessibility.xml), so no other app's screen is read;
 * - [PairingCodeParser] only acts when the Settings pairing dialog wording
 *   and a standalone 6-digit code are both on screen;
 * - the code lives in memory for the pairing call only: never stored,
 *   never logged (see [PairingCodeParser.redact]);
 * - after one pairing attempt, success or failure, the service disables
 *   itself. Darren turns it on again himself if he pairs again.
 *
 * Android still requires Darren's own taps to enable Developer Options and
 * Wireless debugging and to open the pairing dialog; no app may do those,
 * and this service does not try.
 */
class PairingAccessibilityService : AccessibilityService() {

    @Volatile private var attempted = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (attempted || event == null) return
        if (event.packageName?.toString() != SETTINGS_PACKAGE) return
        val root = rootInActiveWindow ?: return
        val texts = mutableListOf<String>()
        collectTexts(root, texts, depth = 0)
        val info = PairingCodeParser.parse(texts) ?: return
        attempted = true
        Logger.i(TAG, PairingCodeParser.redact(info))
        thread { pairAndStop(info) }
    }

    override fun onInterrupt() { /* nothing held; pairing runs on its own thread */ }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > MAX_DEPTH || out.size > MAX_TEXTS) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectTexts(it, out, depth + 1) }
        }
    }

    private fun pairAndStop(info: PairingCodeParser.PairingInfo) {
        val endpoint = if (info.host != null && info.port != null) info.host to info.port
            else discoverPairingEndpoint()
        val ok = endpoint != null &&
            WirelessAdb.pair(this, endpoint.first, endpoint.second, info.code)
        getSharedPreferences("survival", MODE_PRIVATE).edit {
            putBoolean("adbPaired", ok); putBoolean("adbFailed", !ok)
        }
        Logger.i(TAG, "auto pairing ${if (ok) "succeeded" else "failed"}; service disabling itself")
        android.os.Handler(mainLooper).post {
            Toast.makeText(
                this,
                getString(if (ok) R.string.survival_auto_pair_ok else R.string.survival_auto_pair_failed),
                Toast.LENGTH_LONG,
            ).show()
            // One pairing, then off. Re-pairing is Darren's tap again.
            disableSelf()
        }
    }

    /** mDNS fallback when the dialog text carried no IP:port. */
    private fun discoverPairingEndpoint(): Pair<String, Int>? {
        val nsd = getSystemService(NsdManager::class.java) ?: return null
        val latch = java.util.concurrent.CountDownLatch(1)
        val found = java.util.concurrent.atomic.AtomicReference<Pair<String, Int>?>(null)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        i.host?.hostAddress?.let { found.set(it to i.port) }
                        latch.countDown()
                    }
                })
            }
        }
        return try {
            nsd.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
            found.get()
        } catch (e: Exception) {
            Logger.w(TAG, "pairing mDNS discovery failed", e); null
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        }
    }

    companion object {
        private const val TAG = "PairingCapture"
        const val SETTINGS_PACKAGE = "com.android.settings"
        private const val MAX_DEPTH = 24
        private const val MAX_TEXTS = 400

        /** Whether Darren has this service turned on right now. */
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val mine = "${context.packageName}/${PairingAccessibilityService::class.java.name}"
            return enabled.split(':').any { it.equals(mine, ignoreCase = true) }
        }
    }
}
