package io.github.brownkemosabe.dynamoscrobble

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesignMotionDeviceTest {
    @Test fun placeholderStaysCloseToBase() {
        val base = 0xFF202020.toInt()
        val c = DesignMotion.placeholderColor(base, "artist|x")
        assertEquals(0xFF, (c ushr 24) and 0xFF)
        listOf(16, 8, 0).forEach { sh -> assertTrue(kotlin.math.abs(((c shr sh) and 0xFF) - ((base shr sh) and 0xFF)) < 60) }
    }
}
