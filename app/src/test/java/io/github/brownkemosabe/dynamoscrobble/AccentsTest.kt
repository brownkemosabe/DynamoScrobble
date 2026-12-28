package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccentsTest {
    @Test fun accentsAreDistinctAndUnknownKeysFallBack() {
        assertEquals(Accents.all.size, Accents.all.map { it.key }.toSet().size)
        assertEquals(Accents.all.size, Accents.all.map { it.main }.toSet().size)
        assertTrue(Accents.all.none { it.main == it.fresh })
        assertEquals("amber", Accents.of("from a newer version").key)
        assertEquals("amber", Accents.of(null).key)
    }
}
