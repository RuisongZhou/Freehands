package dev.freehands.live

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The user's API key, sealed by a key that never leaves this phone's Keystore. Never logged. */
object LiveKey {
    private const val ALIAS = "freehands.live"
    private const val CIPHER = "AES/GCM/NoPadding"

    fun has(context: Context) = file(context).length() > 0

    fun save(context: Context, value: String) {
        val key = value.trim()
        if (key.isEmpty()) return clear(context)
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, seal()) }
        file(context).writeBytes(cipher.iv + cipher.doFinal(key.toByteArray()))
    }

    fun read(context: Context): String? = runCatching {
        val bytes = file(context).readBytes()
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.DECRYPT_MODE, seal(), GCMParameterSpec(128, bytes, 0, 12)) }
        String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }.getOrNull()

    fun clear(context: Context) {
        file(context).delete()
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, "live.key")

    private fun seal(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
        }.generateKey()
    }
}
