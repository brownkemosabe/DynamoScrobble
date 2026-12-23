package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RestoreEngineJournalTest {

    private class FakeJournal : RestoreJournalStore {
        var text: String? = null
        var unreadable = false
        var failNextWrite = false
        var clearFails = false

        override fun read(): JournalRead = when {
            unreadable -> JournalRead.Unreadable
            else -> text?.let { JournalRead.Present(it) } ?: JournalRead.Absent
        }

        override fun write(text: String) {
            if (failNextWrite) {
                failNextWrite = false
                throw IOException("write failed")
            }
            this.text = text
        }

        override fun clear(): Boolean {
            if (clearFails) return false
            text = null
            return true
        }
    }

    private class FakeCrypto : RestoreJournalCrypto {
        var failOpen = false

        override fun seal(plaintext: String, aad: String): String = "$aad\u0000$plaintext"

        override fun open(sealed: String, aad: String): String? {
            if (failOpen) return null
            val prefix = "$aad\u0000"
            if (!sealed.startsWith(prefix)) return null
            return sealed.substring(prefix.length)
        }
    }

    private class FakeSettings : RestoreSettingsStore {
        val values = LinkedHashMap<String, PrefValue?>()
        var failApply = false
        var lieTimes = 0

        override fun snapshot(keys: Collection<String>): Map<String, PrefValue?> = keys.associateWith { values[it] }

        override fun applyChanges(changes: Map<String, PrefValue?>): Boolean {
            if (failApply) return false
            for ((key, value) in changes) {
                if (value == null) values.remove(key) else values[key] = value
            }
            if (lieTimes > 0) {
                lieTimes--
                values["accent_theme"] = PrefValue.Str("corrupted")
            }
            return true
        }
    }

    private class FakeSecure : RestoreSecureStore {
        val raw = LinkedHashMap<String, String?>()
        val plain = LinkedHashMap<String, String>()
        var failRewrap = false
        var failRawRestore = false

        override fun rawSnapshot(keys: Collection<String>): Map<String, String?> = keys.associateWith { raw[it] }

        override fun rawRestore(values: Map<String, String?>): Boolean {
            if (failRawRestore) return false
            for ((key, value) in values) {
                if (value == null) raw.remove(key) else raw[key] = value
            }
            return true
        }

        override fun rewrap(key: String, plaintext: String): Boolean {
            if (failRewrap) return false
            val value = plaintext.trim()
            if (value.isEmpty()) {
                raw.remove(key)
                plain.remove(key)
            } else {
                raw[key] = "ct:$value"
                plain[key] = value
            }
            return true
        }

        override fun read(key: String): String = plain[key].orEmpty()
    }

    private val journal = FakeJournal()
    private val crypto = FakeCrypto()
    private val settings = FakeSettings()
    private val secure = FakeSecure()

    private fun engine() = RestoreEngine(
        journal = journal,
        crypto = crypto,
        settings = settings,
        secure = secure,
        now = { 500L },
        newTransactionId = { "tx-1" },
    )

    private fun plan() = RestorePlan(
        settings = mapOf("accent_theme" to PrefValue.Str("violet")),
        credentials = mapOf("lb_token" to "new-token"),
        identities = emptyMap(),
    )

    private fun seed() {
        settings.values["accent_theme"] = PrefValue.Str("amber")
        secure.raw["lb_token"] = "ct:old-token"
        secure.plain["lb_token"] = "old-token"
    }

    @Test
    fun applyCommitsEverythingThenClearsTheJournal() {
        seed()
        val result = engine().apply(plan())
        assertTrue(result.isSuccess)
        assertEquals(PrefValue.Str("violet"), settings.values["accent_theme"])
        assertEquals("new-token", secure.plain["lb_token"])
        assertNull(journal.text)
    }

    @Test
    fun journalWriteFailureChangesNothing() {
        seed()
        journal.failNextWrite = true
        val result = engine().apply(plan())
        assertTrue(result.isFailure)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
        // Rollback restores the raw ciphertext before-image; the fake's decrypted view is not authoritative.
        assertEquals("ct:old-token", secure.raw["lb_token"])
        assertNull(journal.text)
    }

    @Test
    fun aSurvivingJournalBlocksANewApply() {
        seed()
        journal.text = "{}"
        assertTrue(engine().apply(plan()).isFailure)
    }

    @Test
    fun settingsFailureKeepsTheJournalUntilAWorkingRollback() {
        seed()
        settings.failApply = true
        val result = engine().apply(plan())
        assertTrue(result.isFailure)
        // The same broken store cannot roll back either: the journal must survive, never be dropped.
        assertNotNull(journal.text)

        settings.failApply = false
        assertEquals(RecoveryResult.RolledBack, engine().recoverPendingRestore())
        assertNull(journal.text)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
    }

    @Test
    fun credentialFailureRollsSettingsBack() {
        seed()
        secure.failRewrap = true
        val result = engine().apply(plan())
        assertTrue(result.isFailure)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
        assertEquals("ct:old-token", secure.raw["lb_token"])
        assertNull(journal.text)
    }

    @Test
    fun readBackMismatchRollsBack() {
        seed()
        settings.lieTimes = 1
        val result = engine().apply(plan())
        assertTrue(result.isFailure)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
        // Rollback restores the raw ciphertext before-image; the fake's decrypted view is not authoritative.
        assertEquals("ct:old-token", secure.raw["lb_token"])
        assertNull(journal.text)
    }

    @Test
    fun failedRollbackKeepsTheJournalAndRecoveryCanFinishLater() {
        seed()
        secure.failRewrap = true
        secure.failRawRestore = true
        assertTrue(engine().apply(plan()).isFailure)
        assertNotNull(journal.text)

        secure.failRawRestore = false
        assertEquals(RecoveryResult.RolledBack, engine().recoverPendingRestore())
        assertNull(journal.text)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
        assertEquals("old-token", secure.plain["lb_token"])
    }

    @Test
    fun interruptedBeforeSettingsIsRolledBackAtStartup() {
        seed()
        settings.failApply = true
        journal.clearFails = true
        assertTrue(engine().apply(plan()).isFailure)
        assertNotNull(journal.text)

        settings.failApply = false
        journal.clearFails = false
        assertEquals(RecoveryResult.RolledBack, engine().recoverPendingRestore())
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
        assertNull(journal.text)
    }

    @Test
    fun corruptJournalIsPreservedNeverApplied() {
        seed()
        journal.text = "{not a journal"
        val result = engine().recoverPendingRestore()
        assertTrue(result is RecoveryResult.Failed && result.journalPreserved)
        assertEquals("{not a journal", journal.text)
        assertEquals(PrefValue.Str("amber"), settings.values["accent_theme"])
    }

    @Test
    fun journalThatFailsAuthenticationIsPreserved() {
        seed()
        secure.failRewrap = true
        journal.clearFails = true
        assertTrue(engine().apply(plan()).isFailure)
        assertNotNull(journal.text)

        crypto.failOpen = true
        assertTrue(engine().recoverPendingRestore() is RecoveryResult.Failed)
        assertNotNull(journal.text)
    }

    @Test
    fun unreadableJournalFailsClosed() {
        journal.unreadable = true
        assertTrue(engine().recoverPendingRestore() is RecoveryResult.Failed)
    }

    @Test
    fun noJournalIsNothingToDo() {
        assertEquals(RecoveryResult.NothingToDo, engine().recoverPendingRestore())
    }

    // --- Queue guard ------------------------------------------------------------------------------------------

    private fun snapshot(lbSqlite: Int = 0, lbFiles: Int = 0, lastfm: Int = 0, other: Int = 0) = QueueSnapshot(
        sqlite = buildMap {
            if (lbSqlite > 0) put(QueueGuard.DEST_LB, lbSqlite)
            if (lastfm > 0) put(QueueGuard.DEST_LASTFM, lastfm)
            if (other > 0) put("SOMETHING", other)
        },
        lbFileQueue = lbFiles,
    )

    @Test
    fun noQueuedWorkNeverBlocks() {
        assertTrue(
            QueueGuard.blockers(
                snapshot(),
                currentIdentities = mapOf("verified_username" to "alice"),
                restoredIdentities = mapOf("verified_username" to "bob"),
                restoredCredentials = mapOf("lb_token" to "x"),
            ).isEmpty()
        )
    }

    @Test
    fun sameQueuedIdentityIsAllowed() {
        assertTrue(
            QueueGuard.blockers(
                snapshot(lbFiles = 2),
                currentIdentities = mapOf("verified_username" to "alice"),
                restoredIdentities = mapOf("verified_username" to "Alice"),
                restoredCredentials = mapOf("lb_token" to "x"),
            ).isEmpty()
        )
    }

    @Test
    fun differentQueuedIdentityBlocks() {
        assertEquals(
            listOf("ListenBrainz"),
            QueueGuard.blockers(
                snapshot(lbSqlite = 1, lbFiles = 1),
                currentIdentities = mapOf("verified_username" to "alice"),
                restoredIdentities = mapOf("verified_username" to "bob"),
                restoredCredentials = mapOf("lb_token" to "x"),
            ),
        )
    }

    @Test
    fun unknownIdentityBlocksBecauseItCannotBeCompared() {
        assertEquals(
            listOf("ListenBrainz"),
            QueueGuard.blockers(
                snapshot(lbFiles = 1),
                currentIdentities = emptyMap(),
                restoredIdentities = mapOf("verified_username" to "bob"),
                restoredCredentials = mapOf("lb_token" to "x"),
            ),
        )
        assertEquals(
            listOf("ListenBrainz"),
            QueueGuard.blockers(
                snapshot(lbFiles = 1),
                currentIdentities = mapOf("verified_username" to "alice"),
                restoredIdentities = emptyMap(),
                restoredCredentials = mapOf("lb_token" to "x"),
            ),
        )
    }

    @Test
    fun removingTheCredentialWhileWorkIsQueuedBlocks() {
        assertEquals(
            listOf("ListenBrainz"),
            QueueGuard.blockers(
                snapshot(lbFiles = 3),
                currentIdentities = mapOf("verified_username" to "alice"),
                restoredIdentities = mapOf("verified_username" to "alice"),
                restoredCredentials = mapOf("lb_token" to "  "),
            ),
        )
    }

    @Test
    fun lastfmQueueIsCheckedWithItsOwnIdentity() {
        assertEquals(
            listOf("Last.fm"),
            QueueGuard.blockers(
                snapshot(lastfm = 4),
                currentIdentities = mapOf("lfm_username" to "dj"),
                restoredIdentities = mapOf("lfm_username" to "someone-else"),
                restoredCredentials = mapOf("lfm_session_key" to "s"),
            ),
        )
    }

    @Test
    fun unknownDestinationBlocksConservatively() {
        assertEquals(
            listOf("Queued work"),
            QueueGuard.blockers(
                snapshot(other = 1),
                currentIdentities = emptyMap(),
                restoredIdentities = emptyMap(),
                restoredCredentials = emptyMap(),
            ),
        )
    }
}
