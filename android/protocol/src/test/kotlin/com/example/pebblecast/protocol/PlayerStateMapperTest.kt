package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * protocol.md §10: "State mapping incl. unknown -> UNKNOWN".
 *
 * The Cast integers are the ones pinned in protocol.md §8; the Cast SDK is not on this build's
 * classpath and must never be.
 */
class PlayerStateMapperTest {

    @Test
    fun `maps the states this revision models`() {
        assertEquals(PlaybackState.IDLE, PlayerStateMapper.fromCastPlayerState(1))
        assertEquals(PlaybackState.PLAYING, PlayerStateMapper.fromCastPlayerState(2))
        assertEquals(PlaybackState.PAUSED, PlayerStateMapper.fromCastPlayerState(3))
        assertEquals(PlaybackState.BUFFERING, PlayerStateMapper.fromCastPlayerState(4))
    }

    @Test
    fun `maps cast LOADING to BUFFERING`() {
        assertEquals(PlaybackState.BUFFERING, PlayerStateMapper.fromCastPlayerState(5))
    }

    @Test
    fun `maps cast UNKNOWN to UNKNOWN`() {
        assertEquals(PlaybackState.UNKNOWN, PlayerStateMapper.fromCastPlayerState(0))
    }

    @Test
    fun `maps anything unrecognised to UNKNOWN rather than guessing`() {
        assertEquals(PlaybackState.UNKNOWN, PlayerStateMapper.fromCastPlayerState(6))
        assertEquals(PlaybackState.UNKNOWN, PlayerStateMapper.fromCastPlayerState(99))
        assertEquals(PlaybackState.UNKNOWN, PlayerStateMapper.fromCastPlayerState(-1))
        assertEquals(PlaybackState.UNKNOWN, PlayerStateMapper.fromCastPlayerState(Int.MAX_VALUE))
    }

    @Test
    fun `playback state round trips through its wire code`() {
        for (state in PlaybackState.entries) {
            assertEquals(state, PlaybackState.fromCode(state.code))
        }
        assertEquals(PlaybackState.UNKNOWN, PlaybackState.fromCode(9))
    }
}
