package io.github.brownkemosabe.dynamoscrobble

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
 *
 * Nothing here ever logs a value, a ciphertext or a key.
 */
object SecurePrefs {
    private const val PREF_FILE = "dynamo_secure_prefs"
    private const val KEY_ALIAS = "dynamo_scrobble_aes_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    /**
     * Set while the startup gate is recovering a restore or migrating legacy credentials. Reads return empty until it
     * clears, so no service or screen can act on a half-restored credential. Boot code that legitimately needs the
     * value uses [withReads] on its own thread only.
     */
    @Volatile
    private var readsBlockedGlobal = false

    private val bootOverride: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    internal fun blockReads(blocked: Boolean) {
        readsBlockedGlobal = blocked
    }

    internal fun readsBlocked(): Boolean = readsBlockedGlobal && bootOverride.get() != true

    /** Runs [block] with credential reads allowed on this thread only. Only for the startup gate's own boot steps. */
    internal fun <T> withReads(block: () -> T): T {
        val previous = bootOverride.get()
        bootOverride.set(true)
        try {
            return block()
        } finally {
            bootOverride.set(previous)
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun putSecret(context: Context, key: String, value: String): Boolean = write(context, key, value, synchronous = false)

    /**
     * Same as [putSecret] but commits before returning. Used by the restore path and the legacy migration, where the
     * caller must know the value is on disk before it deletes the plaintext source or clears its journal.
     */
    fun putSecretSync(context: Context, key: String, value: String): Boolean =
        write(context, key, value, synchronous = true)

    private fun write(context: Context, key: String, value: String, synchronous: Boolean): Boolean {
        // During startup recovery nothing may change the ciphertext that the journal is protecting.
        if (readsBlocked()) return false
        val trimmed = value.trim()
        val editor = prefs(context).edit()
        if (trimmed.isEmpty()) {
            editor.remove(key)
            return if (synchronous) editor.commit() else { editor.apply(); true }
        }
        // Fail closed: never persist a secret in plaintext. Caller can check the return value.
        val encoded = runCatching { encrypt(trimmed) }.getOrNull() ?: return false
        editor.putString(key, encoded)
        if (!synchronous) { editor.apply(); return true }
        if (!editor.commit()) return false
        // A synchronous write must be readable back; callers delete plaintext or clear a journal after it.
        return prefs(context).getString(key, null) == encoded
    }

    /**
     * Values already unlocked in this process, each with the exact stored text it came from. The Keystore takes milliseconds per
     * read and screens ask on every tap. A changed or removed entry no longer matches its stored text, so it is never served stale.
     */
    private val unlocked = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    fun getSecret(context: Context, key: String): String {
        if (readsBlocked()) return ""
        val stored = prefs(context).getString(key, null) ?: run { unlocked.remove(key); return "" }
        unlocked[key]?.let { (cipher, plain) -> if (cipher == stored) return plain }
        // Legacy plaintext entries from older builds: migrate to encrypted storage, or drop them.
        if (stored.startsWith("PLAIN:")) {
            val legacy = stored.removePrefix("PLAIN:")
            if (!putSecret(context, key, legacy)) prefs(context).edit().remove(key).apply()
            return legacy
        }
        return runCatching { decrypt(stored).also { unlocked[key] = stored to it } }.getOrElse { t ->
            // Only a permanent failure (bad tag/tampered entry, or a key the Keystore invalidated) justifies
            // deleting the ciphertext. A transient failure (e.g. device still locked, provider hiccup) must keep it.
            var cause: Throwable? = t
            var permanent = false
            while (cause != null) {
                if (cause is javax.crypto.AEADBadTagException ||
                    cause is android.security.keystore.KeyPermanentlyInvalidatedException
                ) { permanent = true; break }
                cause = cause.cause
            }
            if (permanent) prefs(context).edit().remove(key).apply()
            ""
        }
    }

    /**
     * Raw stored strings exactly as they sit on disk (ciphertext, or a legacy plaintext marker), for the restore
     * journal's before-image. No decryption, no interpretation.
     */
    fun rawSnapshot(context: Context, keys: Collection<String>): Map<String, String?> {
        val prefs = prefs(context)
        return keys.associateWith { prefs.getString(it, null) }
    }

    fun rawKeys(context: Context): Set<String> = prefs(context).all.keys.toSet()

    /**
     * Writes raw stored strings back verbatim (used only to roll a journaled restore back). A null value removes the
     * key. Commits, and reports whether it took.
     */
    fun rawRestore(context: Context, values: Map<String, String?>): Boolean {
        val editor = prefs(context).edit()
        for ((key, value) in values) {
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        return editor.commit()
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
        if (combined.size < 2) throw javax.crypto.AEADBadTagException("short ciphertext")
        val ivLen = combined[0].toInt() and 0xFF
        if (ivLen <= 0 || 1 + ivLen > combined.size) throw javax.crypto.AEADBadTagException("bad iv")
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ct = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
