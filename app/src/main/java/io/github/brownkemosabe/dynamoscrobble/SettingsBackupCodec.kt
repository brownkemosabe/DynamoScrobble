package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Type of one backed-up preference, fixed by the allowlist below. */
enum class PrefType { STRING, BOOLEAN, INT, LONG, FLOAT, STRING_SET }

/** One typed preference value. The same value round-trips through SharedPreferences, JSON and the envelope. */
sealed class PrefValue {
    abstract val type: PrefType

    data class Str(val value: String) : PrefValue() {
        override val type get() = PrefType.STRING
    }

    data class Bool(val value: Boolean) : PrefValue() {
        override val type get() = PrefType.BOOLEAN
    }

    data class IntVal(val value: Int) : PrefValue() {
        override val type get() = PrefType.INT
    }

    data class LongVal(val value: Long) : PrefValue() {
        override val type get() = PrefType.LONG
    }

    data class FloatVal(val value: Float) : PrefValue() {
        override val type get() = PrefType.FLOAT
    }

    data class StrSet(val values: Set<String>) : PrefValue() {
        override val type get() = PrefType.STRING_SET
    }

    /** The raw value a SharedPreferences editor takes. */
    fun toAny(): Any = when (this) {
        is Str -> value
        is Bool -> value
        is IntVal -> value
        is LongVal -> value
        is FloatVal -> value
        is StrSet -> values.toSet()
    }

    companion object {
        /**
         * Maps a stored preference to a typed value, but only when its type matches what the allowlist expects.
         * A mismatch is not coerced: it is left out of the backup rather than restored with a different meaning.
         */
        fun fromAny(raw: Any?, expected: PrefType): PrefValue? = when (expected) {
            PrefType.STRING -> (raw as? String)?.let { Str(it) }
            PrefType.BOOLEAN -> (raw as? Boolean)?.let { Bool(it) }
            PrefType.INT -> when (raw) {
                is Int -> IntVal(raw)
                is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) IntVal(raw.toInt()) else null
                else -> null
            }
            PrefType.LONG -> when (raw) {
                is Long -> LongVal(raw)
                is Int -> LongVal(raw.toLong())
                else -> null
            }
            PrefType.FLOAT -> (raw as? Float)?.let { FloatVal(it) }
            PrefType.STRING_SET -> (raw as? Set<*>)?.let { set ->
                if (set.all { it is String }) StrSet(set.filterIsInstance<String>().toSet()) else null
            }
        }
    }
}

/**
 * Settings and credentials backup envelope, v1.
 *
 * Pure JVM: org.json plus JCA only, no Android types, so the whole format is unit-testable.
 * Outer envelope is JSON with the header in clear (schema, app version, exported_at, KDF parameters, IV) and one
 * Base64 ciphertext field. The header is bound to the ciphertext as AES-GCM associated data, so editing any header
 * field (including the schema or the iteration count) makes decryption fail instead of silently changing meaning.
 *
 * Key derivation: PBKDF2-HMAC-SHA256, 600000 iterations, 16-byte random salt, 256-bit key.
 * Encryption: AES-256-GCM, 12-byte random IV, 128-bit tag.
 *
 * The passphrase array passed in is wiped before returning, in every path.
 */
object SettingsBackupCodec {

    const val SCHEMA_PREFIX = "dynamoscrobble.settings-backup/"
    const val SCHEMA_VERSION = 1
    const val SCHEMA = "$SCHEMA_PREFIX$SCHEMA_VERSION"
    const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val KDF_ITERATIONS = 600_000
    const val KDF_KEY_BITS = 256
    const val SALT_BYTES = 16
    const val IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val CIPHER_ALGORITHM = "AES/GCM/NoPadding"

    /** The only settings that may ever leave the device in a backup, with their expected type. */
    val SETTINGS_ALLOWLIST: Map<String, PrefType> = linkedMapOf(
        "enable_listenbrainz" to PrefType.BOOLEAN,
        "use_music_map" to PrefType.BOOLEAN,
        "enable_lastfm" to PrefType.BOOLEAN,
        "scrobble_poweramp" to PrefType.BOOLEAN,
        "scrobble_yt_music" to PrefType.BOOLEAN,
        "scrobble_tunein" to PrefType.BOOLEAN,
        "scrobble_tidal" to PrefType.BOOLEAN,
        "scrobble_spotify" to PrefType.BOOLEAN,
        "ignore_spotify_connect" to PrefType.BOOLEAN,
        "scrobble_apple_music" to PrefType.BOOLEAN,
        "preferred_streamer_pkg" to PrefType.STRING,
        "preferred_local_player_pkg" to PrefType.STRING,
        "play_own_files_with" to PrefType.STRING,
        "added_local_players" to PrefType.STRING_SET,
        Marks.HEARTS to PrefType.STRING_SET,
        Marks.SHELF to PrefType.STRING_SET,
        Marks.SHELF_OFF to PrefType.STRING_SET,
        "accent_theme" to PrefType.STRING,
        "nav_bar_style" to PrefType.STRING,
        "nav_glass_frost" to PrefType.STRING,
        "nav_show_labels" to PrefType.BOOLEAN,
        "nav_glass_accent_border" to PrefType.BOOLEAN,
        "album_req" to PrefType.BOOLEAN,
        "release_mbid_req" to PrefType.BOOLEAN,
        "artist_mbid_req" to PrefType.BOOLEAN,
        "recording_mbid_req" to PrefType.BOOLEAN,
        "battery_safe_pulse" to PrefType.BOOLEAN,
        "ota_daily_check" to PrefType.BOOLEAN,
        "cache_ceiling_mb" to PrefType.INT,
        "privacy_accepted_v1" to PrefType.BOOLEAN,
        "walkthrough_done_v1" to PrefType.BOOLEAN,
        "verified_username" to PrefType.STRING,
        "lfm_username" to PrefType.STRING,
        "discogs_username" to PrefType.STRING,
        MusicMarks.NOT_MUSIC to PrefType.STRING_SET,
        MusicMarks.IS_MUSIC to PrefType.STRING_SET,
    )

    /** SecurePrefs credential keys. Only these five are ever exported, never raw Keystore or SecurePrefs XML. */
    val CREDENTIAL_KEYS: List<String> = listOf("lb_token", "discogs_token", "lfm_api_key", "lfm_api_secret", "lfm_session_key")

    /** Identity names carried with the credentials so a restore can be checked against queued work. */
    val IDENTITY_KEYS: List<String> = listOf("verified_username", "lfm_username", "discogs_username")

    data class Payload(
        val settings: Map<String, PrefValue> = emptyMap(),
        val credentials: Map<String, String> = emptyMap(),
        val identities: Map<String, String> = emptyMap(),
    )

    data class EnvelopeHeader(val schema: String, val appVersion: String, val exportedAt: Long)

    enum class FailureKind {
        /** Not a backup file, or the envelope is structurally broken. */
        MALFORMED,

        /** Written by a newer app version: refuse rather than guess. */
        UNSUPPORTED_SCHEMA,

        /** Wrong passphrase, or the envelope or header was edited. Deliberately not distinguished. */
        WRONG_PASSPHRASE_OR_TAMPERED,

        /** Decrypted, but the payload is not a valid v1 payload. */
        INVALID_PAYLOAD,
    }

    sealed class DecodeResult {
        data class Ok(val payload: Payload, val header: EnvelopeHeader) : DecodeResult()
        data class Failure(val kind: FailureKind) : DecodeResult()
    }

    fun encode(
        payload: Payload,
        passphrase: CharArray,
        appVersion: String,
        exportedAt: Long,
        salt: ByteArray = randomBytes(SALT_BYTES),
        iv: ByteArray = randomBytes(IV_BYTES),
    ): String {
        try {
            require(salt.size == SALT_BYTES) { "bad salt length" }
            require(iv.size == IV_BYTES) { "bad iv length" }
            val saltB64 = b64e(salt)
            val ivB64 = b64e(iv)
            val aad = aad(SCHEMA, appVersion, exportedAt, KDF_ITERATIONS, saltB64, ivB64, GCM_TAG_BITS)
            val key = deriveKey(passphrase, salt)
            val plain = payloadToJson(payload).toString().toByteArray(StandardCharsets.UTF_8)
            val ct = encrypt(key, iv, plain, aad)
            return JSONObject().apply {
                put("schema", SCHEMA)
                put("app_version", appVersion)
                put("exported_at", exportedAt)
                put("kdf", JSONObject().apply {
                    put("alg", KDF_ALGORITHM)
                    put("iterations", KDF_ITERATIONS)
                    put("salt", saltB64)
                })
                put("cipher", JSONObject().apply {
                    put("alg", CIPHER_ALGORITHM)
                    put("iv", ivB64)
                    put("tag_bits", GCM_TAG_BITS)
                })
                put("payload", b64e(ct))
            }.toString(2)
        } finally {
            passphrase.fill('\u0000')
        }
    }

    fun decode(text: String, passphrase: CharArray): DecodeResult {
        var result: DecodeResult = DecodeResult.Failure(FailureKind.MALFORMED)
        try {
            result = decodeInner(text, passphrase)
        } catch (t: Throwable) {
            result = DecodeResult.Failure(FailureKind.MALFORMED)
        } finally {
            passphrase.fill('\u0000')
        }
        return result
    }

    private fun decodeInner(text: String, passphrase: CharArray): DecodeResult {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        val schema = root.optString("schema", "")
        if (!schema.startsWith(SCHEMA_PREFIX)) return DecodeResult.Failure(FailureKind.MALFORMED)
        val version = schema.removePrefix(SCHEMA_PREFIX).toIntOrNull()
            ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        if (version > SCHEMA_VERSION) return DecodeResult.Failure(FailureKind.UNSUPPORTED_SCHEMA)
        if (version < 1) return DecodeResult.Failure(FailureKind.MALFORMED)

        val appVersion = root.optString("app_version", "")
        val exportedAt = root.optLong("exported_at", -1L)
        if (exportedAt < 0L) return DecodeResult.Failure(FailureKind.MALFORMED)

        val kdf = root.optJSONObject("kdf") ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        if (kdf.optString("alg", "") != KDF_ALGORITHM) return DecodeResult.Failure(FailureKind.MALFORMED)
        val iterations = kdf.optInt("iterations", 0)
        // Never accept a weaker KDF than we write: a downgraded iteration count is a tamper signal, not a preference.
        if (iterations < KDF_ITERATIONS) return DecodeResult.Failure(FailureKind.MALFORMED)
        val saltB64 = kdf.optString("salt", "")

        val cipher = root.optJSONObject("cipher") ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        if (cipher.optString("alg", "") != CIPHER_ALGORITHM) return DecodeResult.Failure(FailureKind.MALFORMED)
        val ivB64 = cipher.optString("iv", "")
        val tagBits = cipher.optInt("tag_bits", 0)
        if (tagBits != GCM_TAG_BITS) return DecodeResult.Failure(FailureKind.MALFORMED)

        val payloadB64 = root.optString("payload", "")
        val salt = b64d(saltB64) ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        if (salt.size != SALT_BYTES) return DecodeResult.Failure(FailureKind.MALFORMED)
        val iv = b64d(ivB64) ?: return DecodeResult.Failure(FailureKind.MALFORMED)
        if (iv.size != IV_BYTES) return DecodeResult.Failure(FailureKind.MALFORMED)
        val cipherText = b64d(payloadB64) ?: return DecodeResult.Failure(FailureKind.MALFORMED)

        val aad = aad(schema, appVersion, exportedAt, iterations, saltB64, ivB64, tagBits)
        val key = deriveKey(passphrase, salt)
        val plain = runCatching { decrypt(key, iv, cipherText, aad) }.getOrNull()
            ?: return DecodeResult.Failure(FailureKind.WRONG_PASSPHRASE_OR_TAMPERED)
        val payload = parsePayload(plain) ?: return DecodeResult.Failure(FailureKind.INVALID_PAYLOAD)
        return DecodeResult.Ok(payload, EnvelopeHeader(schema, appVersion, exportedAt))
    }

    private fun payloadToJson(payload: Payload): JSONObject {
        val settings = JSONObject()
        for ((key, value) in payload.settings) {
            if (key !in SETTINGS_ALLOWLIST) continue
            settings.put(key, JSONObject().put("type", value.type.name.lowercase()).put("value", valueToJson(value)))
        }
        val credentials = JSONObject()
        for ((key, value) in payload.credentials) {
            if (key in CREDENTIAL_KEYS) credentials.put(key, value)
        }
        val identities = JSONObject()
        for ((key, value) in payload.identities) {
            if (key in IDENTITY_KEYS) identities.put(key, value)
        }
        return JSONObject().apply {
            put("schema", SCHEMA)
            put("settings", settings)
            put("credentials", credentials)
            put("identities", identities)
        }
    }

    private fun parsePayload(plain: ByteArray): Payload? {
        val root = runCatching { JSONObject(String(plain, StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        val schema = root.optString("schema", "")
        if (schema != SCHEMA) return null

        val settings = LinkedHashMap<String, PrefValue>()
        val settingsObj = root.optJSONObject("settings") ?: JSONObject()
        for (key in settingsObj.keys()) {
            val expected = SETTINGS_ALLOWLIST[key] ?: continue // allowlist is the boundary in both directions
            val entry = settingsObj.optJSONObject(key) ?: continue
            val declared = entry.optString("type", "")
            if (declared != expected.name.lowercase()) continue
            val value = jsonToValue(expected, entry.opt("value")) ?: continue
            settings[key] = value
        }

        val credentials = LinkedHashMap<String, String>()
        val credsObj = root.optJSONObject("credentials") ?: JSONObject()
        for (key in credsObj.keys()) {
            if (key !in CREDENTIAL_KEYS) continue
            val v = credsObj.opt(key)
            if (v is String) credentials[key] = v
        }

        val identities = LinkedHashMap<String, String>()
        val idsObj = root.optJSONObject("identities") ?: JSONObject()
        for (key in idsObj.keys()) {
            if (key !in IDENTITY_KEYS) continue
            val v = idsObj.opt(key)
            if (v is String) identities[key] = v
        }
        return Payload(settings, credentials, identities)
    }

    private fun valueToJson(value: PrefValue): Any = when (value) {
        is PrefValue.Str -> value.value
        is PrefValue.Bool -> value.value
        is PrefValue.IntVal -> value.value
        is PrefValue.LongVal -> value.value
        is PrefValue.FloatVal -> value.value
        is PrefValue.StrSet -> JSONArray(value.values.sorted())
    }

    private fun jsonToValue(expected: PrefType, raw: Any?): PrefValue? = when (expected) {
        PrefType.STRING -> (raw as? String)?.let { PrefValue.Str(it) }
        PrefType.BOOLEAN -> (raw as? Boolean)?.let { PrefValue.Bool(it) }
        PrefType.INT -> (raw as? Int)?.let { PrefValue.IntVal(it) }
        PrefType.LONG -> (raw as? Long)?.let { PrefValue.LongVal(it) }
        PrefType.FLOAT -> (raw as? Number)?.let { PrefValue.FloatVal(it.toFloat()) }
        PrefType.STRING_SET -> (raw as? JSONArray)?.let { arr ->
            PrefValue.StrSet(
                (0 until arr.length())
                    .mapNotNull { i -> arr.optString(i).takeIf { s -> s.isNotBlank() } }
                    .toSet()
            )
        }
    }

    private fun aad(
        schema: String,
        appVersion: String,
        exportedAt: Long,
        iterations: Int,
        saltB64: String,
        ivB64: String,
        tagBits: Int,
    ): ByteArray = buildString {
        append(schema).append('\n')
        append(appVersion).append('\n')
        append(exportedAt).append('\n')
        append(KDF_ALGORITHM).append('\n')
        append(iterations).append('\n')
        append(saltB64).append('\n')
        append(CIPHER_ALGORITHM).append('\n')
        append(ivB64).append('\n')
        append(tagBits)
    }.toByteArray(StandardCharsets.UTF_8)

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, KDF_ITERATIONS, KDF_KEY_BITS)
        try {
            return SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun encrypt(key: ByteArray, iv: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    private fun decrypt(key: ByteArray, iv: ByteArray, cipherText: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(cipherText)
    }

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private fun b64e(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun b64d(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text) }.getOrNull()
}
