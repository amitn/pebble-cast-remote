package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** protocol.md §10: "Volume clamped at 0 and 100" and "Volume delta clamped to +/-20". */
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
}
