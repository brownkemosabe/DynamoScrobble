package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MbidStoreTest {
    private var disk: String? = null
    private var t = 1_000L
    private fun store() = MbidStore({ disk }, { disk = it }, { t })

    @Test fun foundIdSurvivesRestart() {
        store().put("daft punk", "abc")
        assertEquals(MbidStore.Hit.Found("abc"), store().get("daft punk"))
    }

    @Test fun unknownKeyIsMiss() {
        assertTrue(store().get("nobody") is MbidStore.Hit.Miss)
    }

    @Test fun noMatchIsRememberedThenExpires() {
        store().put("ghost", "")
        assertTrue(store().get("ghost") is MbidStore.Hit.KnownNone)
        t += MbidStore.NONE_TTL_MS + 1
        assertTrue(store().get("ghost") is MbidStore.Hit.Miss)
    }

    @Test fun foundIdExpiresAfterNinetyDays() {
        store().put("a", "id1")
        t += MbidStore.FOUND_TTL_MS + 1
        assertTrue(store().get("a") is MbidStore.Hit.Miss)
    }

    @Test fun corruptStorageIsIgnored() {
        disk = "not json"
        assertTrue(store().get("a") is MbidStore.Hit.Miss)
    }

    @Test fun sizeIsCapped() {
        val s = store()
        repeat(MbidStore.MAX_ENTRIES + 20) { s.put("k$it", "id$it") }
        assertTrue(s.get("k0") is MbidStore.Hit.Miss)
        assertEquals(MbidStore.Hit.Found("id${MbidStore.MAX_ENTRIES + 19}"), s.get("k${MbidStore.MAX_ENTRIES + 19}"))
    }
}
