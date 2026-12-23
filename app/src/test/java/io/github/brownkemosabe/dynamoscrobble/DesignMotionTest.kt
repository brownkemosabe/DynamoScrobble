package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.*
import org.junit.Test

class DesignMotionTest {
    @Test fun hueIsStableAndInRange() {
        listOf("artist|a", "ARTIST|A", "", "\u00e9 \u30a2", "x".repeat(500)).forEach {
            val h = DesignMotion.placeholderHue(it)
            assertTrue(h in 0..359)
            assertEquals(h, DesignMotion.placeholderHue(it))
        }
        assertEquals(DesignMotion.placeholderHue("Abc"), DesignMotion.placeholderHue("aBC"))
    }
}
