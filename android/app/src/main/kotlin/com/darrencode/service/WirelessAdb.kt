package com.darrencode.service

import android.content.Context
import android.os.Build
import com.darrencode.util.Logger
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.Security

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
        val dir = File(context.filesDir, "wireless-adb").apply { mkdirs() }
        val keyFile = File(dir, "adb_key.pkcs8")
        val certFile = File(dir, "adb_cert.der")
        val key: PrivateKey
        val cert: Certificate
        if (keyFile.exists() && certFile.exists()) {
            key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(certFile.inputStream())
        } else {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048, SecureRandom.getInstance("SHA1PRNG"))
            val pair = gen.generateKeyPair()
            key = pair.private
            cert = selfSigned(pair.public, key)
            keyFile.writeBytes(key.encoded)
            certFile.writeBytes(cert.encoded)
        }
        return Manager(key, cert).also { manager = it }
    }

    private fun selfSigned(publicKey: java.security.PublicKey, privateKey: PrivateKey): Certificate {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
        val name = X500Name("CN=DarrenCode")
        val notBefore = Date()
        val notAfter = Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000)
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(System.currentTimeMillis()), notBefore, notAfter, name, publicKey)
        val signer = JcaContentSignerBuilder("SHA512withRSA")
            .setProvider(BouncyCastleProvider.PROVIDER_NAME).build(privateKey)
        return JcaX509CertificateConverter()
            .setProvider(BouncyCastleProvider.PROVIDER_NAME)
            .getCertificate(builder.build(signer))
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
