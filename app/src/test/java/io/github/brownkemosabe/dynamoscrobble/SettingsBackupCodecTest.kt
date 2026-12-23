package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupCodecTest {

    private val secret = "super-secret-token-value"

    private val payload = SettingsBackupCodec.Payload(
        settings = mapOf(
            "enable_listenbrainz" to PrefValue.Bool(true),
            "accent_theme" to PrefValue.Str("amber"),
            "cache_ceiling_mb" to PrefValue.IntVal(200),
        ),
        credentials = mapOf("lb_token" to secret, "lfm_session_key" to "session-value"),
        identities = mapOf("verified_username" to "someone"),
    )

    private fun encode(passphrase: CharArray = "correct horse battery staple".toCharArray()): String =
        SettingsBackupCodec.encode(
            payload = payload,
            passphrase = passphrase,
            appVersion = "0.433",
            exportedAt = 1_700_000_000L,
            salt = ByteArray(SettingsBackupCodec.SALT_BYTES) { 1 },
            iv = ByteArray(SettingsBackupCodec.IV_BYTES) { 2 },
        )

    private fun decodeOk(text: String, passphrase: String = "correct horse battery staple"): SettingsBackupCodec.DecodeResult.Ok {
        val result = SettingsBackupCodec.decode(text, passphrase.toCharArray())
        assertTrue("expected a valid backup, got $result", result is SettingsBackupCodec.DecodeResult.Ok)
        return result as SettingsBackupCodec.DecodeResult.Ok
    }

    @Test
    fun roundTripRestoresEveryField() {
        val decoded = decodeOk(encode())
        assertEquals("0.433", decoded.header.appVersion)
        assertEquals(1_700_000_000L, decoded.header.exportedAt)
        assertEquals(PrefValue.Bool(true), decoded.payload.settings["enable_listenbrainz"])
        assertEquals(PrefValue.Str("amber"), decoded.payload.settings["accent_theme"])
        assertEquals(PrefValue.IntVal(200), decoded.payload.settings["cache_ceiling_mb"])
        assertEquals(secret, decoded.payload.credentials["lb_token"])
        assertEquals("someone", decoded.payload.identities["verified_username"])
    }

    @Test
    fun wrongPassphraseFailsGenerically() {
        val result = SettingsBackupCodec.decode(encode(), "not the right passphrase".toCharArray())
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.WRONG_PASSPHRASE_OR_TAMPERED),
            result,
        )
        assertFalse(result.toString().contains(secret))
    }

    @Test
    fun tamperedPayloadFails() {
        val obj = JSONObject(encode())
        val payloadText = obj.getString("payload")
        obj.put("payload", (if (payloadText[0] == 'A') "B" else "A") + payloadText.substring(1))
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.WRONG_PASSPHRASE_OR_TAMPERED),
            SettingsBackupCodec.decode(obj.toString(), "correct horse battery staple".toCharArray()),
        )
    }

    @Test
    fun tamperedHeaderFailsBecauseTheHeaderIsAuthenticated() {
        val obj = JSONObject(encode())
        obj.put("app_version", "9.999")
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.WRONG_PASSPHRASE_OR_TAMPERED),
            SettingsBackupCodec.decode(obj.toString(), "correct horse battery staple".toCharArray()),
        )
    }

    @Test
    fun weakerKdfParametersAreRejected() {
        val obj = JSONObject(encode())
        obj.getJSONObject("kdf").put("iterations", 1000)
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.MALFORMED),
            SettingsBackupCodec.decode(obj.toString(), "correct horse battery staple".toCharArray()),
        )
    }

    @Test
    fun newerSchemaIsRejected() {
        val obj = JSONObject(encode())
        obj.put("schema", "dynamoscrobble.settings-backup/2")
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.UNSUPPORTED_SCHEMA),
            SettingsBackupCodec.decode(obj.toString(), "correct horse battery staple".toCharArray()),
        )
    }

    @Test
    fun garbageIsMalformed() {
        assertEquals(
            SettingsBackupCodec.DecodeResult.Failure(SettingsBackupCodec.FailureKind.MALFORMED),
            SettingsBackupCodec.decode("not a backup at all", "whatever passphrase".toCharArray()),
        )
    }

    @Test
    fun allowlistExcludesEverythingElseAndWronglyTypedValues() {
        val wide = SettingsBackupCodec.Payload(
            settings = mapOf(
                "accent_theme" to PrefValue.Str("violet"),
                "not_an_allowed_key" to PrefValue.Str("nope"),
                // Cache ceiling is an INT in the allowlist: a string of the same name must not sneak in.
                "cache_ceiling_mb" to PrefValue.Str("999"),
            ),
            credentials = mapOf("lb_token" to "t", "unknown_credential" to "nope"),
            identities = mapOf("verified_username" to "u", "unknown_identity" to "nope"),
        )
        val text = SettingsBackupCodec.encode(wide, "correct horse battery staple".toCharArray(), "0.433", 1L)
        val decoded = decodeOk(text)
        assertEquals(setOf("accent_theme"), decoded.payload.settings.keys)
        assertEquals(setOf("lb_token"), decoded.payload.credentials.keys)
        assertEquals(setOf("verified_username"), decoded.payload.identities.keys)
        assertNull(decoded.payload.settings["not_an_allowed_key"])
    }

    @Test
    fun envelopeNeverContainsAPlaintextSecret() {
        val text = encode()
        assertFalse(text.contains(secret))
        assertFalse(text.contains("session-value"))
    }

    @Test
    fun passphraseArrayIsWipedAfterUse() {
        val passphrase = "correct horse battery staple".toCharArray()
        SettingsBackupCodec.encode(payload, passphrase, "0.433", 1L)
        assertTrue(passphrase.all { it == '\u0000' })

        val again = "correct horse battery staple".toCharArray()
        SettingsBackupCodec.decode(encode(), again)
        assertTrue(again.all { it == '\u0000' })
    }

    @Test
    fun randomSaltAndIvMakeEachEnvelopeDifferent() {
        val a = SettingsBackupCodec.encode(payload, "correct horse battery staple".toCharArray(), "0.433", 1L)
        val b = SettingsBackupCodec.encode(payload, "correct horse battery staple".toCharArray(), "0.433", 1L)
        assertFalse(a == b)
    }
}
