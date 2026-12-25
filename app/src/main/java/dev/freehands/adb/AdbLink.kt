package dev.freehands.adb

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.freehands.shell.ShellLink
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * This phone's own wireless debugging, reached over loopback. It is used for
 * one thing: starting the shell helper. The connection closes right after.
 */
class AdbLink private constructor(private val context: Context) : AbsAdbConnectionManager() {
    private val dir = File(context.noBackupFilesDir, "adb").apply { mkdirs() }
    private val keyFile = File(dir, "key.pk8")
    private val certFile = File(dir, "cert.der")
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setHostAddress(HOST)
        if (!keyFile.exists() || !certFile.exists()) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=Freehands")
            val holder = JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(System.currentTimeMillis()), Date(System.currentTimeMillis() - DAY),
                Date(System.currentTimeMillis() + 3650 * DAY), name, pair.public,
            ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(holder.encoded)
        }
        key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    }

    override fun getPrivateKey() = key
    override fun getCertificate() = cert
    override fun getDeviceName() = "Freehands"

    /** Pairs with the code the system dialog shows. Throws with the reason when refused. */
    @Synchronized
    fun pairWith(port: Int, code: String) {
        check(pair(HOST, port, code)) { "配对被拒绝" }
        prefs(context).edit().putBoolean(PAIRED, true).apply()
    }

    /**
     * Connects and starts the helper. Null once the helper has reported in,
     * otherwise what went wrong in words for the user.
     */
    @Synchronized
    fun startHelper(timeoutMs: Long = 15_000): String? {
        try {
            if (!connectTls(context, timeoutMs)) return "连不上无线调试，请确认它已打开"
            openStream("shell:${ShellStarter.command(context)}").use { stream ->
                // The stream can stay open after the command ends, so its answer is what counts.
                val answer = stream.openInputStream().bufferedReader().lineSequence()
                    .map { it.trim() }.firstOrNull { it == ShellStarter.STARTED || it == ShellStarter.FAILED }
                Log.i(TAG, "starter: $answer")
                if (answer != ShellStarter.STARTED) return "系统没有让助手运行"
            }
        } catch (_: AdbPairingRequiredException) {
            prefs(context).edit().putBoolean(PAIRED, false).apply()
            return "需要重新配对"
        } catch (e: Exception) {
            Log.w(TAG, "startHelper", e)
            return "启动失败：${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { disconnect() }
        }
        val until = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < until) {
            if (ShellLink.service.value != null) return null
            Thread.sleep(50)
        }
        return "助手没有启动成功"
    }

    companion object {
        private const val TAG = "FreehandsAdb"
        private const val HOST = "127.0.0.1"
        private const val DAY = 86_400_000L
        private const val PAIRED = "paired"
        @Volatile private var instance: AdbLink? = null

        /** Makes a key on first use: keep it off the main thread. */
        fun get(context: Context): AdbLink = instance ?: synchronized(this) {
            instance ?: AdbLink(context.applicationContext).also { instance = it }
        }

        fun prefs(context: Context) = context.getSharedPreferences("freehands", Context.MODE_PRIVATE)!!
        fun paired(context: Context) = prefs(context).getBoolean(PAIRED, false)

        fun usbOn(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1

        fun wirelessOn(context: Context) = Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1

        /**
         * Brings the helper back without the user, which needs the one-time
         * WRITE_SECURE_SETTINGS grant and Wi-Fi. The system ends the helper
         * together with its debugging service, so wireless debugging goes back
         * off only when we turned it on and USB debugging keeps that service up.
         */
        fun restore(context: Context): String? {
            if (ShellLink.service.value != null) return null
            if (!paired(context)) return "还没有配对"
            val mayToggle = context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val turnOn = !wirelessOn(context)
            if (turnOn) {
                if (!mayToggle) return "请先打开无线调试"
                Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
            }
            return try {
                get(context).startHelper(if (turnOn) 25_000 else 15_000)
            } finally {
                val started = ShellLink.service.value != null
                if (turnOn && (usbOn(context) || !started)) Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0)
            }
        }
    }
}
