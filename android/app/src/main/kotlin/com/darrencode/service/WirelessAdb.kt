package com.darrencode.service

import android.content.Context
import android.os.Build
import com.darrencode.util.Logger
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.Date
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.security.auth.x500.X500Principal

/**
 * Built-in wireless ADB client (libadb-android, Apache-2.0 option): DarrenCode
 * pairs with this phone's own Wireless debugging using the 6-digit code, so
 * the survival boost no longer depends on the Shizuku app. The RSA key and
 * certificate live in app-private storage only. Pairing/connect/commands run
 * only after an explicit tap in Background survival.
 */
object WirelessAdb {
    private const val TAG = "WirelessAdb"

    enum class AdbState { NOT_PAIRED, PAIRED, CONNECTED, FAILED }

    fun adbState(paired: Boolean, connected: Boolean, failed: Boolean): AdbState = when {
        connected -> AdbState.CONNECTED
        failed -> AdbState.FAILED
        paired -> AdbState.PAIRED
        else -> AdbState.NOT_PAIRED
    }

    fun adbLabel(state: AdbState): String = when (state) {
        AdbState.NOT_PAIRED -> "Wireless ADB: not paired"
        AdbState.PAIRED -> "Wireless ADB: paired, not connected"
        AdbState.CONNECTED -> "Wireless ADB: connected"
        AdbState.FAILED -> "Wireless ADB: failed, see result below"
    }

    @Volatile private var manager: Manager? = null

    private class Manager(private val key: PrivateKey, private val cert: Certificate) :
        AbsAdbConnectionManager() {
        init { setApi(Build.VERSION.SDK_INT) }
        override fun getPrivateKey(): PrivateKey = key
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "DarrenCode"
    }

    @Synchronized
    private fun manager(context: Context): Manager {
        manager?.let { return it }
        // Key stays in AndroidKeyStore (app-private, non-exportable); the
        // self-signed certificate is generated with the key pair.
        val alias = "darrencode-wireless-adb"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val notBefore = Date()
            val notAfter = Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000)
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setCertificateSubject(X500Principal("CN=DarrenCode"))
                .setCertificateSerialNumber(java.math.BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(notBefore)
                .setCertificateNotAfter(notAfter)
                .setDigests(KeyProperties.DIGEST_SHA512, KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                .apply { initialize(spec) }.generateKeyPair()
        }
        val entry = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        return Manager(entry.privateKey, entry.certificate).also { manager = it }
    }

    fun isConnected(): Boolean = try { manager?.isConnected == true } catch (_: Exception) { false }

    /** Pair with the pairing service endpoint discovered by mDNS. */
    fun pair(context: Context, host: String, port: Int, code: String): Boolean = try {
        manager(context).pair(host, port, code)
    } catch (e: Exception) { Logger.w(TAG, "ADB pair failed", e); false }

    /** Discover the TLS connect endpoint by mDNS and connect. */
    fun connect(context: Context): Boolean = try {
        val m = manager(context)
        m.isConnected || m.autoConnect(context, 10_000)
    } catch (e: Exception) { Logger.w(TAG, "ADB connect failed", e); false }

    /** Run one shell command, return exit-marker output or null on failure. */
    fun shell(context: Context, command: String): String? = try {
        val stream = manager(context).openStream("shell:$command; echo __DC_EXIT__\$?")
        stream.openInputStream().bufferedReader().use { it.readText() }
    } catch (e: Exception) { Logger.w(TAG, "ADB shell failed: $command", e); null }

    fun applyBoost(context: Context): List<Int> =
        ShizukuSurvival.commands(context.packageName).map { cmd ->
            val out = shell(context, cmd)
            val code = out?.substringAfterLast("__DC_EXIT__")?.trim()?.toIntOrNull()
            code ?: -1
        }
}
