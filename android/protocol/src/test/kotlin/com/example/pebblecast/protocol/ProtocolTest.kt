package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class ProtocolTest {

    /**
     * protocol.md §0. The UUID appears verbatim in exactly two places — here and
     * `watch/package.json` — and this test is the tripwire on the Kotlin side. A drift shows up
     * as a failing test rather than as a companion app no watch can reach.
     */
    @Test
    fun `APP_UUID is the literal from protocol md section 0`() {
        assertEquals("0ebdd2a5-36fa-46c8-9bb5-f398e486a1be", Protocol.APP_UUID.toString())
        assertEquals(UUID.fromString("0ebdd2a5-36fa-46c8-9bb5-f398e486a1be"), Protocol.APP_UUID)
    }

    @Test
    fun `protocol version is 1`() {
        assertEquals(1, Protocol.VERSION)
    }

    @Test
    fun `keys match protocol md section 1`() {
        assertEquals(0, Protocol.KEY_PROTOCOL_VERSION)
        assertEquals(1, Protocol.KEY_MESSAGE_TYPE)
        assertEquals(2, Protocol.KEY_REQUEST_ID)
        assertEquals(3, Protocol.KEY_COMMAND)
        assertEquals(4, Protocol.KEY_ARGUMENT)
        assertEquals(10, Protocol.KEY_CAST_CONNECTED)
        assertEquals(11, Protocol.KEY_PLAYBACK_STATE)
        assertEquals(12, Protocol.KEY_VOLUME_PERCENT)
        assertEquals(13, Protocol.KEY_MUTED)
        assertEquals(14, Protocol.KEY_TITLE)
        assertEquals(15, Protocol.KEY_POSITION_SECONDS)
        assertEquals(16, Protocol.KEY_DURATION_SECONDS)
        assertEquals(17, Protocol.KEY_DEVICE_NAME)
        assertEquals(20, Protocol.KEY_ERROR_CODE)
        assertEquals(21, Protocol.KEY_ERROR_TEXT)
    }

    @Test
    fun `message types match protocol md section 2`() {
        assertEquals(1, Protocol.MSG_COMMAND)
        assertEquals(2, Protocol.MSG_STATUS)
        assertEquals(3, Protocol.MSG_ACK)
        assertEquals(4, Protocol.MSG_ERROR)
    }

    @Test
    fun `commands match protocol md section 3`() {
        assertEquals(1, Protocol.CMD_GET_STATUS)
        assertEquals(2, Protocol.CMD_TOGGLE_PLAY_PAUSE)
        assertEquals(3, Protocol.CMD_VOLUME_DELTA)
        assertEquals(4, Protocol.CMD_TOGGLE_MUTE)
        assertEquals(5, Protocol.CMD_SEEK_DELTA)
    }

    @Test
    fun `playback states match protocol md section 4`() {
        assertEquals(0, PlaybackState.IDLE.code)
        assertEquals(1, PlaybackState.PLAYING.code)
        assertEquals(2, PlaybackState.PAUSED.code)
        assertEquals(3, PlaybackState.BUFFERING.code)
        assertEquals(4, PlaybackState.UNKNOWN.code)
    }

    @Test
    fun `error codes match protocol md section 5`() {
        assertEquals(0, Protocol.ERROR_NONE)
        assertEquals(1, Protocol.ERROR_VERSION_MISMATCH)
        assertEquals(2, Protocol.ERROR_NO_SESSION)
        assertEquals(3, Protocol.ERROR_NO_MEDIA)
        assertEquals(4, Protocol.ERROR_COMMAND_FAILED)
        assertEquals(5, Protocol.ERROR_UNSUPPORTED)
        assertEquals(6, Protocol.ERROR_MALFORMED)
    }

    /** These are the C buffer sizes from §7, so they include the terminating NUL. */
    @Test
    fun `string budgets match the C buffers in protocol md section 7`() {
        assertEquals(60, Protocol.TITLE_MAX_BYTES)
        assertEquals(32, Protocol.DEVICE_NAME_MAX_BYTES)
        assertEquals(48, Protocol.ERROR_TEXT_MAX_BYTES)
    }
}
