// Kotlin - storage/AtRestCipher.kt - preference blob encryption
package com.mobileagent.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts/decrypts preference JSON blobs at rest. Injectable so JVM tests
 * never touch AndroidKeyStore. */
interface AtRestCipher {
    fun encrypt(plain: String): String

    /** null when the blob cannot be read (key lost / corrupted). */
    fun decrypt(stored: String): String?
}

/** Production cipher: Android Keystore AES-GCM under alias
 * `mobileagent_prefs_v1`, stored as `enc1:<base64(iv + ciphertext)>`. */
class KeystoreAtRestCipher(
    private val alias: String = ALIAS,
) : AtRestCipher {
    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + ciphertext
        return PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith(PREFIX)) return stored
        return try {
            val raw = Base64.decode(stored.substring(PREFIX.length), Base64.NO_WRAP)
            if (raw.size <= IV_SIZE) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(128, raw.copyOfRange(0, IV_SIZE)),
            )
            val plain = String(
                cipher.doFinal(raw.copyOfRange(IV_SIZE, raw.size)),
                Charsets.UTF_8,
            )
            plain.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val ALIAS = "mobileagent_prefs_v1"
        const val PREFIX = "enc1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val IV_SIZE = 12
    }
}
