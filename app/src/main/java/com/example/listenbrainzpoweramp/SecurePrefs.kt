package com.example.listenbrainzpoweramp

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive credentials (ListenBrainz token, Last.fm API key/secret/session)
 * using Android Keystore AES-256-GCM inside private SharedPreferences.
 */
object SecurePrefs {
    private const val PREF_FILE = "dynamo_secure_prefs"
    private const val KEY_ALIAS = "dynamo_scrobble_aes_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun putSecret(context: Context, key: String, value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs(context).edit().remove(key).apply()
            return true
        }
        // Fail closed: never persist a secret in plaintext. Caller can check the return value.
        val encoded = runCatching { encrypt(trimmed) }.getOrNull() ?: return false
        prefs(context).edit().putString(key, encoded).apply()
        return true
    }

    fun getSecret(context: Context, key: String): String {
        val stored = prefs(context).getString(key, null) ?: return ""
        // Legacy plaintext entries from older builds: migrate to encrypted storage, or drop them.
        if (stored.startsWith("PLAIN:")) {
            val legacy = stored.removePrefix("PLAIN:")
            if (!putSecret(context, key, legacy)) prefs(context).edit().remove(key).apply()
            return legacy
        }
        return runCatching { decrypt(stored) }.getOrElse {
            // Keystore was reset or the entry is corrupt: remove it so the UI asks for sign-in again.
            prefs(context).edit().remove(key).apply()
            ""
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ct = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
