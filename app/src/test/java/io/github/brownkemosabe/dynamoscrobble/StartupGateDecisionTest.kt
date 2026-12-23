package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupGateDecisionTest {

    @Test
    fun gateOpensOnlyWhenNeitherStepFailed() {
        assertTrue(StartupDecision.gateReady(BootPhase.NOT_NEEDED, BootPhase.NOT_NEEDED))
        assertTrue(StartupDecision.gateReady(BootPhase.SUCCEEDED, BootPhase.NOT_NEEDED))
        assertTrue(StartupDecision.gateReady(BootPhase.NOT_NEEDED, BootPhase.SUCCEEDED))
        assertTrue(StartupDecision.gateReady(BootPhase.SUCCEEDED, BootPhase.SUCCEEDED))
    }

    @Test
    fun anyFailureFailsClosed() {
        assertFalse(StartupDecision.gateReady(BootPhase.FAILED, BootPhase.NOT_NEEDED))
        assertFalse(StartupDecision.gateReady(BootPhase.NOT_NEEDED, BootPhase.FAILED))
        assertFalse(StartupDecision.gateReady(BootPhase.FAILED, BootPhase.FAILED))
        assertFalse(StartupDecision.gateReady(BootPhase.SUCCEEDED, BootPhase.FAILED))
    }

    @Test
    fun recoveryScreenIsRequiredAfterAnyFailure() {
        assertFalse(StartupDecision.recoveryRequired(BootPhase.NOT_NEEDED, BootPhase.NOT_NEEDED))
        assertTrue(StartupDecision.recoveryRequired(BootPhase.FAILED, BootPhase.NOT_NEEDED))
        assertTrue(StartupDecision.recoveryRequired(BootPhase.NOT_NEEDED, BootPhase.FAILED))
    }

    @Test
    fun legacyTokenDecision() {
        assertEquals(LegacyTokenMigration.Action.NOTHING, LegacyTokenMigration.decide(null, false))
        assertEquals(LegacyTokenMigration.Action.NOTHING, LegacyTokenMigration.decide("   ", false))
        assertEquals(LegacyTokenMigration.Action.MIGRATE_THEN_REMOVE, LegacyTokenMigration.decide("abc", false))
        // SecurePrefs already holds a token: keep it, only drop the plaintext copy.
        assertEquals(LegacyTokenMigration.Action.REMOVE_PLAINTEXT_ONLY, LegacyTokenMigration.decide("abc", true))
    }
}
