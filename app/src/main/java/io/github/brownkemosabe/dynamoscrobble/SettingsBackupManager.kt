package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A decrypted, validated backup ready to be applied. Held in memory only; never persisted. */
data class RestorePlan(
    val settings: Map<String, PrefValue>,
    val credentials: Map<String, String>,
    val identities: Map<String, String>,
)

/**
 * Result of inspecting a backup file. [plan] is the decrypted content and stays internal: the UI sees counts and
 * names, never a secret. [blockers] are the reasons a restore must not proceed (queued work for a destination whose
 * restored account differs or cannot be compared).
 */
class BackupPreview(
    val ok: Boolean,
    val error: String = "",
    val appVersion: String = "",
    val exportedAt: Long = 0L,
    val settingCount: Int = 0,
    val credentialNames: List<String> = emptyList(),
    val identityNames: List<String> = emptyList(),
    val blockers: List<String> = emptyList(),
    internal val plan: RestorePlan? = null,
) {
    val canApply: Boolean get() = ok && plan != null && blockers.isEmpty()
}

/** What happened when a surviving restore journal was handled at startup. */
sealed class RecoveryResult {
    data object NothingToDo : RecoveryResult()
    data object RolledBack : RecoveryResult()

    /** The restore had already been applied and verified; only the journal cleanup was incomplete. */
    data object Committed : RecoveryResult()

    /** The journal is kept (never blindly applied) and the startup gate must fail closed. */
    data class Failed(val journalPreserved: Boolean, val committed: Boolean = false) : RecoveryResult()

    val ok: Boolean get() = this !is Failed
}

class RestoreException(message: String) : Exception(message)

// --- Journal seams -----------------------------------------------------------------------------------------------

sealed class JournalRead {
    data object Absent : JournalRead()
    data class Present(val text: String) : JournalRead()
    data object Unreadable : JournalRead()
}

interface RestoreJournalStore {
    fun read(): JournalRead
    fun write(text: String)
    fun clear(): Boolean
}

/** Authenticated seal over the journal payload. The Android implementation uses an Android Keystore key. */
interface RestoreJournalCrypto {
    fun seal(plaintext: String, aad: String): String
    fun open(sealed: String, aad: String): String?
}

/** Typed read/write of the settings preferences, synchronous. A null value means "key absent". */
interface RestoreSettingsStore {
    fun snapshot(keys: Collection<String>): Map<String, PrefValue?>
    fun applyChanges(changes: Map<String, PrefValue?>): Boolean
}

/** Raw SecurePrefs access: before-images are the stored ciphertext, never a re-encryption. */
interface RestoreSecureStore {
    fun rawSnapshot(keys: Collection<String>): Map<String, String?>
    fun rawRestore(values: Map<String, String?>): Boolean
    fun rewrap(key: String, plaintext: String): Boolean
    fun read(key: String): String
}

/** Everything the journal needs to put the device back exactly as it was. */
internal data class JournalRecord(
    val transactionId: String,
    val createdAt: Long,
    val settingsBefore: Map<String, PrefValue?>,
    val secureBefore: Map<String, String?>,
    /** True once the restore was applied and read back. Recovery then finalises instead of rolling back. */
    val committed: Boolean = false,
) {
    fun toJson(): JSONObject {
        val settings = JSONObject()
        for ((key, value) in settingsBefore) settings.put(key, value?.let { prefValueToJson(it) } ?: JSONObject.NULL)
        val secure = JSONObject()
        for ((key, value) in secureBefore) secure.put(key, value ?: JSONObject.NULL)
        return JSONObject().apply {
            put("schema", SCHEMA)
            put("transaction_id", transactionId)
            put("created_at", createdAt)
            put("settings_before", settings)
            put("secure_before", secure)
            put("committed", committed)
        }
    }

    companion object {
        const val SCHEMA = "dynamoscrobble.restore-journal/1"

        fun aad(transactionId: String): String = "$SCHEMA\n$transactionId"

        fun fromJson(root: JSONObject): JournalRecord? {
            if (root.optString("schema") != SCHEMA) return null
            val tx = root.optString("transaction_id")
            if (tx.isBlank()) return null
            val settingsObj = root.optJSONObject("settings_before") ?: return null
            val settings = LinkedHashMap<String, PrefValue?>()
            for (key in settingsObj.keys()) {
                if (settingsObj.isNull(key)) {
                    settings[key] = null
                } else {
                    val entry = settingsObj.optJSONObject(key) ?: return null
                    settings[key] = prefValueFromJson(entry) ?: return null
                }
            }
            val secureObj = root.optJSONObject("secure_before") ?: return null
            val secure = LinkedHashMap<String, String?>()
            for (key in secureObj.keys()) {
                secure[key] = if (secureObj.isNull(key)) null else secureObj.optString(key)
            }
            return JournalRecord(tx, root.optLong("created_at", 0L), settings, secure, root.optBoolean("committed", false))
        }
    }
}

private fun prefValueToJson(value: PrefValue): JSONObject = when (value) {
    is PrefValue.Str -> JSONObject().put("t", "s").put("v", value.value)
    is PrefValue.Bool -> JSONObject().put("t", "b").put("v", value.value)
    is PrefValue.IntVal -> JSONObject().put("t", "i").put("v", value.value)
    is PrefValue.LongVal -> JSONObject().put("t", "l").put("v", value.value)
    is PrefValue.FloatVal -> JSONObject().put("t", "f").put("v", value.value.toDouble())
    is PrefValue.StrSet -> JSONObject().put("t", "ss").put("v", JSONArray(value.values.sorted()))
}

private fun prefValueFromJson(entry: JSONObject): PrefValue? = when (entry.optString("t")) {
    "s" -> PrefValue.Str(entry.optString("v"))
    "b" -> PrefValue.Bool(entry.optBoolean("v"))
    "i" -> PrefValue.IntVal(entry.optInt("v"))
    "l" -> PrefValue.LongVal(entry.optLong("v"))
    "f" -> PrefValue.FloatVal(entry.optDouble("v").toFloat())
    "ss" -> {
        val arr = entry.optJSONArray("v") ?: JSONArray()
        PrefValue.StrSet((0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet())
    }
    else -> null
}

// --- Queue guard ------------------------------------------------------------------------------------------------

/** Counts of work waiting to be sent. Identities are never stored in the payloads, so they are compared separately. */
data class QueueSnapshot(
    val sqlite: Map<String, Int> = emptyMap(),
    val lbFileQueue: Int = 0,
) {
    fun total(destination: String): Int =
        (sqlite[destination] ?: 0) + (if (destination == QueueGuard.DEST_LB) lbFileQueue else 0)
}

/**
 * Conservative restore guard: queued work belongs to an account, and replacing that account's credential would send
 * the queue somewhere it was not meant to go (or strand it). Blocks when the destination has queued work and the
 * restored identity differs from the current one, or either side is unknown and therefore cannot be compared.
 */
object QueueGuard {
    const val DEST_LB = "LB"
    const val DEST_LASTFM = "LASTFM"

    fun blockers(
        snapshot: QueueSnapshot,
        currentIdentities: Map<String, String>,
        restoredIdentities: Map<String, String>,
        restoredCredentials: Map<String, String>,
    ): List<String> {
        val out = LinkedHashSet<String>()

        fun checkDestination(label: String, queued: Int, credentialKey: String, identityKey: String) {
            if (queued <= 0) return
            val restoredCred = restoredCredentials[credentialKey]
            if (restoredCred != null && restoredCred.isBlank()) {
                out.add(label)
                return
            }
            val current = currentIdentities[identityKey].orEmpty().trim()
            val restored = restoredIdentities[identityKey].orEmpty().trim()
            if (current.isEmpty() || restored.isEmpty() || !current.equals(restored, ignoreCase = true)) {
                out.add(label)
            }
        }

        checkDestination("ListenBrainz", snapshot.total(DEST_LB), "lb_token", "verified_username")
        checkDestination("Last.fm", snapshot.total(DEST_LASTFM), "lfm_session_key", "lfm_username")

        // A destination we don't recognise may still be credential-backed: block rather than guess.
        val known = setOf(DEST_LB, DEST_LASTFM)
        for ((destination, count) in snapshot.sqlite) {
            if (count > 0 && destination !in known) out.add("Queued work")
        }
        return out.toList()
    }
}

// --- Journaled restore engine -----------------------------------------------------------------------------------

/**
 * Applies a restore as a journaled transaction.
 *
 * 1. Before-images of every touched setting and of the raw SecurePrefs ciphertext are sealed into a journal with an
 *    Android Keystore key (AAD binds schema + transaction id) and written to disk.
 * 2. Settings are committed synchronously, then credentials are re-wrapped through SecurePrefs.
 * 3. Everything is read back; only then is the journal cleared.
 *
 * Any failure, or an interruption that leaves the journal behind, rolls back to the before-images. If rollback cannot
 * be verified the journal is kept and the startup gate fails closed: a corrupt journal is never applied.
 */
class RestoreEngine(
    private val journal: RestoreJournalStore,
    private val crypto: RestoreJournalCrypto,
    private val settings: RestoreSettingsStore,
    private val secure: RestoreSecureStore,
    private val now: () -> Long = { System.currentTimeMillis() / 1000L },
    private val newTransactionId: () -> String = { java.util.UUID.randomUUID().toString() },
) {

    fun apply(plan: RestorePlan): Result<Unit> {
        when (journal.read()) {
            is JournalRead.Present, JournalRead.Unreadable -> return fail("A restore is already pending")
            JournalRead.Absent -> Unit
        }
        val keys = plan.settings.keys + SettingsBackupCodec.CREDENTIAL_KEYS
        val settingsBefore = settings.snapshot(keys)
        val secureBefore = secure.rawSnapshot(SettingsBackupCodec.CREDENTIAL_KEYS)
        val transactionId = newTransactionId()
        val record = JournalRecord(transactionId, now(), settingsBefore, secureBefore)
        try {
            writeJournal(record)
        } catch (t: Throwable) {
            return fail("Could not start the restore")
        }

        if (!settings.applyChanges(plan.settings)) return rollbackAndFail(record)
        for ((key, value) in plan.credentials) {
            if (!secure.rewrap(key, value)) return rollbackAndFail(record)
        }
        if (!verifySettings(plan.settings)) return rollbackAndFail(record)
        if (!verifyCredentials(plan.credentials)) return rollbackAndFail(record)
        if (!journal.clear()) {
            // The new state is live and verified. Mark the journal committed so the next startup finalises
            // instead of silently rolling back a restore the user was told succeeded.
            if (runCatching { writeJournal(record.copy(committed = true)) }.isSuccess) {
                return Result.success(Unit)
            }
            // Could not even mark it: put the old state back so a failure report stays truthful.
            val rolledBack = rollback(record)
            journal.clear()
            return if (rolledBack) fail("Restore was rolled back") else fail("Restore needs recovery")
        }
        return Result.success(Unit)
    }

    fun recoverPendingRestore(): RecoveryResult {
        val text = when (val read = journal.read()) {
            JournalRead.Absent -> return RecoveryResult.NothingToDo
            JournalRead.Unreadable -> return RecoveryResult.Failed(journalPreserved = true)
            is JournalRead.Present -> read.text
        }
        val record = openJournal(text) ?: return RecoveryResult.Failed(journalPreserved = true)
        if (record.committed) {
            // Applied and verified earlier; only cleanup is left. Never roll this back.
            return if (journal.clear()) RecoveryResult.Committed
            else RecoveryResult.Failed(journalPreserved = true, committed = true)
        }
        if (!rollback(record)) return RecoveryResult.Failed(journalPreserved = true)
        return if (journal.clear()) RecoveryResult.RolledBack else RecoveryResult.Failed(journalPreserved = true)
    }

    /** Puts settings and raw credential state back, then reads both back. Returns whether the state is verified. */
    internal fun rollback(record: JournalRecord): Boolean {
        val settingsWritten = settings.applyChanges(record.settingsBefore)
        val secureWritten = secure.rawRestore(record.secureBefore)
        val settingsVerified = settings.snapshot(record.settingsBefore.keys) == record.settingsBefore
        val secureVerified = secure.rawSnapshot(record.secureBefore.keys) == record.secureBefore
        return settingsWritten && secureWritten && settingsVerified && secureVerified
    }

    private fun rollbackAndFail(record: JournalRecord): Result<Unit> {
        val rolledBack = rollback(record)
        if (!rolledBack) return fail("Restore needs recovery")
        return if (journal.clear()) fail("Restore was rolled back") else fail("Restore needs recovery")
    }

    private fun verifySettings(expected: Map<String, PrefValue>): Boolean {
        val current = settings.snapshot(expected.keys)
        return expected.all { (key, value) -> current[key] == value }
    }

    private fun verifyCredentials(expected: Map<String, String>): Boolean =
        expected.all { (key, value) -> secure.read(key) == value.trim() }

    private fun writeJournal(record: JournalRecord) {
        val aad = JournalRecord.aad(record.transactionId)
        val sealed = crypto.seal(record.toJson().toString(), aad)
        val envelope = JSONObject().apply {
            put("schema", JournalRecord.SCHEMA)
            put("transaction_id", record.transactionId)
            put("sealed", sealed)
        }
        journal.write(envelope.toString())
        // Read back before touching anything: a journal that is not on disk is not a journal.
        val readBack = journal.read()
        if (readBack !is JournalRead.Present || openJournal(readBack.text)?.transactionId != record.transactionId) {
            throw IllegalStateException("journal not durable")
        }
    }

    private fun openJournal(text: String): JournalRecord? {
        val envelope = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (envelope.optString("schema") != JournalRecord.SCHEMA) return null
        val transactionId = envelope.optString("transaction_id")
        val sealed = envelope.optString("sealed")
        if (transactionId.isBlank() || sealed.isBlank()) return null
        val plain = crypto.open(sealed, JournalRecord.aad(transactionId)) ?: return null
        val record = runCatching { JournalRecord.fromJson(JSONObject(plain)) }.getOrNull() ?: return null
        return record.takeIf { it.transactionId == transactionId }
    }

    private fun fail(message: String): Result<Unit> = Result.failure(RestoreException(message))
}

// --- Android implementations ------------------------------------------------------------------------------------

private class FileJournalStore(private val file: File) : RestoreJournalStore {
    private val lock = Any()

    override fun read(): JournalRead = synchronized(lock) {
        if (!file.exists()) return JournalRead.Absent
        try {
            JournalRead.Present(file.readText())
        } catch (t: Throwable) {
            JournalRead.Unreadable
        }
    }

    override fun write(text: String) = synchronized(lock) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(StandardCharsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    override fun clear(): Boolean = synchronized(lock) {
        val deleted = file.delete()
        deleted || !file.exists()
    }
}

/** Journal seal: AES-256-GCM under a dedicated Android Keystore key (separate alias from SecurePrefs). */
private class KeystoreJournalCrypto : RestoreJournalCrypto {
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun seal(plaintext: String, aad: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    override fun open(sealed: String, aad: String): String? = runCatching {
        val combined = Base64.getDecoder().decode(sealed)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ct = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        String(cipher.doFinal(ct), StandardCharsets.UTF_8)
    }.getOrNull()

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dynamo_restore_journal_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

private class DefaultPrefsSettingsStore(context: Context) : RestoreSettingsStore {
    private val prefs: SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    override fun snapshot(keys: Collection<String>): Map<String, PrefValue?> {
        val all = prefs.all
        return keys.associateWith { key ->
            val expected = SettingsBackupCodec.SETTINGS_ALLOWLIST[key] ?: return@associateWith null
            PrefValue.fromAny(all[key], expected)
        }
    }

    override fun applyChanges(changes: Map<String, PrefValue?>): Boolean {
        var editor = prefs.edit()
        for ((key, value) in changes) {
            editor = if (value == null) editor.remove(key) else editor.putPrefValue(key, value)
        }
        return editor.commit()
    }

    private fun SharedPreferences.Editor.putPrefValue(key: String, value: PrefValue): SharedPreferences.Editor =
        when (value) {
            is PrefValue.Str -> putString(key, value.value)
            is PrefValue.Bool -> putBoolean(key, value.value)
            is PrefValue.IntVal -> putInt(key, value.value)
            is PrefValue.LongVal -> putLong(key, value.value)
            is PrefValue.FloatVal -> putFloat(key, value.value)
            is PrefValue.StrSet -> putStringSet(key, value.values)
        }
}

private class KeystoreSecureStore(private val context: Context) : RestoreSecureStore {
    override fun rawSnapshot(keys: Collection<String>): Map<String, String?> = SecurePrefs.rawSnapshot(context, keys)
    override fun rawRestore(values: Map<String, String?>): Boolean = SecurePrefs.rawRestore(context, values)
    override fun rewrap(key: String, plaintext: String): Boolean = SecurePrefs.putSecretSync(context, key, plaintext)
    override fun read(key: String): String = SecurePrefs.withReads { SecurePrefs.getSecret(context, key) }
}

private fun queueSnapshot(context: Context): QueueSnapshot {
    val lbFiles = File(context.filesDir, "scrobble_queue")
        .listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.size ?: 0
    return QueueSnapshot(DynamoDbHelper.get(context).pendingDestinations(), lbFiles)
}

// --- Public facade ----------------------------------------------------------------------------------------------

/**
 * Encrypted settings and credentials backup / restore.
 *
 * Export and apply require the startup gate to be ready. Inspect needs no credential read: it decrypts the file in
 * memory, validates it structurally and reports queue blockers, but never claims an account is valid online.
 */
object SettingsBackupManager {
    private const val JOURNAL_FILE = "settings_restore_journal_v1.json"
    const val MIN_PASSPHRASE_LENGTH = 12

    fun isPassphraseLongEnough(passphrase: CharArray): Boolean = passphrase.size >= MIN_PASSPHRASE_LENGTH

    fun export(context: Context, passphrase: CharArray): String {
        if (!StartupGate.requireReady()) throw RestoreException("App is not ready")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        val all = prefs.all
        val settings = LinkedHashMap<String, PrefValue>()
        for ((key, type) in SettingsBackupCodec.SETTINGS_ALLOWLIST) {
            PrefValue.fromAny(all[key], type)?.let { settings[key] = it }
        }
        val credentials = SecurePrefs.withReads {
            SettingsBackupCodec.CREDENTIAL_KEYS
                .mapNotNull { key -> SecurePrefs.getSecret(context, key).takeIf { it.isNotBlank() }?.let { key to it } }
                .toMap()
        }
        val identities = SettingsBackupCodec.IDENTITY_KEYS
            .mapNotNull { key -> prefs.getString(key, "").orEmpty().trim().takeIf { it.isNotBlank() }?.let { key to it } }
            .toMap()
        val payload = SettingsBackupCodec.Payload(settings, credentials, identities)
        return SettingsBackupCodec.encode(
            payload = payload,
            passphrase = passphrase,
            appVersion = AppMeta.VERSION_NAME,
            exportedAt = System.currentTimeMillis() / 1000L,
        )
    }

    fun inspect(context: Context, text: String, passphrase: CharArray): BackupPreview {
        return when (val decoded = SettingsBackupCodec.decode(text, passphrase)) {
            is SettingsBackupCodec.DecodeResult.Failure -> BackupPreview(ok = false, error = message(decoded.kind))
            is SettingsBackupCodec.DecodeResult.Ok -> {
                val payload = decoded.payload
                val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                val currentIdentities = mapOf(
                    "verified_username" to prefs.getString("verified_username", "").orEmpty(),
                    "lfm_username" to prefs.getString("lfm_username", "").orEmpty(),
                )
                val blockers = QueueGuard.blockers(
                    snapshot = queueSnapshot(context),
                    currentIdentities = currentIdentities,
                    restoredIdentities = payload.identities,
                    restoredCredentials = payload.credentials,
                )
                BackupPreview(
                    ok = true,
                    appVersion = decoded.header.appVersion,
                    exportedAt = decoded.header.exportedAt,
                    settingCount = payload.settings.size,
                    credentialNames = payload.credentials.keys.sorted(),
                    identityNames = payload.identities.keys.sorted(),
                    blockers = blockers,
                    plan = RestorePlan(payload.settings, payload.credentials, payload.identities),
                )
            }
        }
    }

    /** Serialises apply/recovery/discard: two restores must never interleave their journals. */
    private val restoreLock = Any()

    fun apply(context: Context, preview: BackupPreview): Result<Unit> = synchronized(restoreLock) {
        applyLocked(context, preview)
    }

    private fun applyLocked(context: Context, preview: BackupPreview): Result<Unit> {
        if (!preview.ok) return Result.failure(RestoreException("Nothing to restore"))
        if (preview.blockers.isNotEmpty()) return Result.failure(RestoreException("Queued work blocks this restore"))
        val plan = preview.plan ?: return Result.failure(RestoreException("Nothing to restore"))
        if (!StartupGate.requireReady()) return Result.failure(RestoreException("App is not ready"))
        // The queue can change between inspect and apply: re-check against the live snapshot, never the cached list.
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        val currentIdentities = mapOf(
            "verified_username" to prefs.getString("verified_username", "").orEmpty(),
            "lfm_username" to prefs.getString("lfm_username", "").orEmpty(),
        )
        val liveBlockers = QueueGuard.blockers(
            snapshot = queueSnapshot(context),
            currentIdentities = currentIdentities,
            restoredIdentities = plan.identities,
            restoredCredentials = plan.credentials,
        )
        if (liveBlockers.isNotEmpty()) return Result.failure(RestoreException("Queued work blocks this restore"))
        return engine(context).apply(plan).onSuccess { DynamoDbHelper.get(context).marksChanged() }
    }

    fun recoverPendingRestore(context: Context): RecoveryResult = synchronized(restoreLock) {
        engine(context).recoverPendingRestore()
    }

    fun hasPendingJournal(context: Context): Boolean = File(context.applicationContext.filesDir, JOURNAL_FILE).exists()

    /**
     * Last resort after the user confirms. Tries recovery first. If rollback cannot be verified, removes every
     * stored credential so no queued play can be sent under a mixed identity, then drops the journal.
     */
    fun discardPendingRestore(context: Context): Boolean = synchronized(restoreLock) {
        val recovered = recoverPendingRestore(context)
        if (recovered.ok) return true
        val file = File(context.applicationContext.filesDir, JOURNAL_FILE)
        // A committed journal is already good state: only the file cleanup is missing, so never wipe credentials.
        if (recovered is RecoveryResult.Failed && recovered.committed) {
            return !file.exists() || file.delete()
        }
        // Rollback could not be verified. Force re-authentication, but only if every credential is verifiably gone;
        // otherwise keep the journal so a later retry can still restore a consistent state.
        val keys = SettingsBackupCodec.CREDENTIAL_KEYS
        if (!SecurePrefs.rawRestore(context.applicationContext, keys.associateWith { null })) return false
        if (SecurePrefs.rawSnapshot(context.applicationContext, keys).values.any { it != null }) return false
        !file.exists() || file.delete()
    }

    private fun engine(context: Context): RestoreEngine = RestoreEngine(
        journal = FileJournalStore(File(context.applicationContext.filesDir, JOURNAL_FILE)),
        crypto = KeystoreJournalCrypto(),
        settings = DefaultPrefsSettingsStore(context),
        secure = KeystoreSecureStore(context),
    )

    private fun message(kind: SettingsBackupCodec.FailureKind): String = when (kind) {
        SettingsBackupCodec.FailureKind.MALFORMED -> "This is not a DynamoScrobble settings backup."
        SettingsBackupCodec.FailureKind.UNSUPPORTED_SCHEMA -> "This backup was made by a newer version of DynamoScrobble."
        SettingsBackupCodec.FailureKind.WRONG_PASSPHRASE_OR_TAMPERED -> "Could not open the backup. Check the passphrase."
        SettingsBackupCodec.FailureKind.INVALID_PAYLOAD -> "The backup contents are not valid."
    }
}
