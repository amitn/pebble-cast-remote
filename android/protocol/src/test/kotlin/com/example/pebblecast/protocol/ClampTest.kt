package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * protocol.md §10: "Volume clamped at 0 and 100", "Volume delta clamped to +/-20" and
 * "Seek delta clamped to +/-300".
 */
class ClampTest {

    @Test
    fun `volume percent passes values already in range`() {
        assertEquals(0, Clamp.volumePercent(0))
        assertEquals(1, Clamp.volumePercent(1))
        assertEquals(40, Clamp.volumePercent(40))
        assertEquals(99, Clamp.volumePercent(99))
        assertEquals(100, Clamp.volumePercent(100))
    }

    @Test
    fun `volume percent clamps below zero`() {
        assertEquals(0, Clamp.volumePercent(-1))
        assertEquals(0, Clamp.volumePercent(-100))
        assertEquals(0, Clamp.volumePercent(Int.MIN_VALUE))
    }

    @Test
    fun `volume percent clamps above one hundred`() {
        assertEquals(100, Clamp.volumePercent(101))
        assertEquals(100, Clamp.volumePercent(1_000))
        assertEquals(100, Clamp.volumePercent(Int.MAX_VALUE))
    }

    @Test
    fun `volume delta passes the plus or minus five the watch actually sends`() {
        assertEquals(5, Clamp.volumeDelta(5))
        assertEquals(-5, Clamp.volumeDelta(-5))
        assertEquals(0, Clamp.volumeDelta(0))
    }

    @Test
    fun `volume delta clamps to plus or minus twenty at the boundary`() {
        assertEquals(20, Clamp.volumeDelta(20))
        assertEquals(-20, Clamp.volumeDelta(-20))
        assertEquals(20, Clamp.volumeDelta(21))
        assertEquals(-20, Clamp.volumeDelta(-21))
    }

    @Test
    fun `volume delta clamps a hostile argument`() {
        assertEquals(20, Clamp.volumeDelta(1_000_000))
        assertEquals(-20, Clamp.volumeDelta(-1_000_000))
        assertEquals(20, Clamp.volumeDelta(Int.MAX_VALUE))
        assertEquals(-20, Clamp.volumeDelta(Int.MIN_VALUE))
    }

    @Test
    fun `seek delta passes the plus or minus thirty the watch actually sends`() {
        assertEquals(30, Clamp.seekDelta(30))
        assertEquals(-30, Clamp.seekDelta(-30))
        assertEquals(0, Clamp.seekDelta(0))
    }

    @Test
    fun `seek delta clamps to plus or minus three hundred at the boundary`() {
        assertEquals(300, Clamp.seekDelta(300))
        assertEquals(-300, Clamp.seekDelta(-300))
        assertEquals(300, Clamp.seekDelta(301))
        assertEquals(-300, Clamp.seekDelta(-301))
        assertEquals(299, Clamp.seekDelta(299))
        assertEquals(-299, Clamp.seekDelta(-299))
    }

    @Test
    fun `seek delta clamps a hostile argument`() {
        assertEquals(300, Clamp.seekDelta(1_000_000))
        assertEquals(-300, Clamp.seekDelta(-1_000_000))
        assertEquals(300, Clamp.seekDelta(Int.MAX_VALUE))
        assertEquals(-300, Clamp.seekDelta(Int.MIN_VALUE))
    }

    @Test
    fun `the seek and volume budgets are not the same number`() {
        // A seek delta is seconds and a volume delta is percentage points; sharing a clamp would
        // silently cap a legal 30-second skip at 20 (protocol.md §3).
        assertEquals(30, Clamp.seekDelta(30))
        assertEquals(20, Clamp.volumeDelta(30))
    }

    // --- seekTargetMs: protocol.md §3 "Seeking" and the two §10 rows the router cannot reach.

    @Test
    fun `a seek inside the media lands where asked`() {
        assertEquals(90_000L, Clamp.seekTargetMs(60_000L, 300_000L, 30))
        assertEquals(30_000L, Clamp.seekTargetMs(60_000L, 300_000L, -30))
    }

    @Test
    fun `seeking past the end saturates at the duration rather than failing`() {
        assertEquals(300_000L, Clamp.seekTargetMs(290_000L, 300_000L, 30))
        assertEquals(300_000L, Clamp.seekTargetMs(300_000L, 300_000L, 300))
    }

    @Test
    fun `seeking before the start saturates at zero rather than going negative`() {
        assertEquals(0L, Clamp.seekTargetMs(5_000L, 300_000L, -30))
        assertEquals(0L, Clamp.seekTargetMs(0L, 300_000L, -300))
    }

    @Test
    fun `live media is unseekable`() {
        // Cast reports live streams as MediaInfo.UNKNOWN_DURATION, which is negative,
        // and an absent duration reaches us as 0.
        assertNull(Clamp.seekTargetMs(60_000L, 0L, 30))
        assertNull(Clamp.seekTargetMs(60_000L, -1L, 30))
    }

    @Test
    fun `a zero delta is a no-op rather than an error`() {
        assertEquals(60_000L, Clamp.seekTargetMs(60_000L, 300_000L, 0))
    }

    @Test
    fun `a hostile delta cannot overflow the target`() {
        // seekDelta() clamps before this is ever called, but do not rely on the caller.
        assertEquals(300_000L, Clamp.seekTargetMs(60_000L, 300_000L, Int.MAX_VALUE))
        assertEquals(0L, Clamp.seekTargetMs(60_000L, 300_000L, Int.MIN_VALUE))
    }
}
