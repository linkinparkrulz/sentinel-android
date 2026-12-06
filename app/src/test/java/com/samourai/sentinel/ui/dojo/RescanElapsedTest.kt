package com.samourai.sentinel.ui.dojo

import org.junit.Assert.assertEquals
import org.junit.Test

class RescanElapsedTest {

    @Test
    fun formatsMinutesAndZeroPaddedSeconds() {
        assertEquals("0:00", formatElapsed(0L))
        assertEquals("0:07", formatElapsed(7_000L))
        assertEquals("1:23", formatElapsed(83_000L))
        assertEquals("10:00", formatElapsed(600_000L))
    }

    @Test
    fun dropsPartialSecondsInsteadOfRoundingUp() {
        assertEquals("0:00", formatElapsed(999L))
        assertEquals("0:59", formatElapsed(59_999L))
        assertEquals("1:00", formatElapsed(60_000L))
    }

    @Test
    fun aBackwardsClockReadsAsZero() {
        assertEquals("0:00", formatElapsed(-5_000L))
    }

    @Test
    fun keepsCountingMinutesPastTheTimeout() {
        // The rescan call is cut off at ten minutes, but the clock may run on
        // while the follow-up refresh finishes. No hours field.
        assertEquals("75:05", formatElapsed(4_505_000L))
    }
}
