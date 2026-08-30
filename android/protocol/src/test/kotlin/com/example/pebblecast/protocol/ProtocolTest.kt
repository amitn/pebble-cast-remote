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

    /** The album-art keys of §1, which slot in around the ones that were already taken. */
    @Test
    fun `album art keys match protocol md section 1`() {
        assertEquals(18, Protocol.KEY_ART_TOKEN)
        assertEquals(22, Protocol.KEY_ART_TOTAL_BYTES)
        assertEquals(23, Protocol.KEY_ART_OFFSET)
        assertEquals(24, Protocol.KEY_ART_DATA)
        assertEquals(25, Protocol.KEY_ART_WIDTH)
        assertEquals(26, Protocol.KEY_ART_HEIGHT)
        assertEquals(27, Protocol.KEY_ART_FORMAT)
    }

    /** A key collision would silently overwrite a field on the wire, so assert they are distinct. */
    @Test
    fun `no two keys share a number`() {
        val keys = listOf(
            Protocol.KEY_PROTOCOL_VERSION, Protocol.KEY_MESSAGE_TYPE, Protocol.KEY_REQUEST_ID,
            Protocol.KEY_COMMAND, Protocol.KEY_ARGUMENT, Protocol.KEY_CAST_CONNECTED,
            Protocol.KEY_PLAYBACK_STATE, Protocol.KEY_VOLUME_PERCENT, Protocol.KEY_MUTED,
            Protocol.KEY_TITLE, Protocol.KEY_POSITION_SECONDS, Protocol.KEY_DURATION_SECONDS,
            Protocol.KEY_DEVICE_NAME, Protocol.KEY_ERROR_CODE, Protocol.KEY_ERROR_TEXT,
            Protocol.KEY_ART_TOKEN, Protocol.KEY_ART_TOTAL_BYTES, Protocol.KEY_ART_OFFSET,
            Protocol.KEY_ART_DATA, Protocol.KEY_ART_WIDTH, Protocol.KEY_ART_HEIGHT,
            Protocol.KEY_ART_FORMAT,
        )
        assertEquals(keys.size, keys.toSet().size, "duplicate key numbers: $keys")
    }

    @Test
    fun `message types match protocol md section 2`() {
        assertEquals(1, Protocol.MSG_COMMAND)
        assertEquals(2, Protocol.MSG_STATUS)
        assertEquals(3, Protocol.MSG_ACK)
        assertEquals(4, Protocol.MSG_ERROR)
        assertEquals(5, Protocol.MSG_ART_CHUNK)
    }

    @Test
    fun `commands match protocol md section 3`() {
        assertEquals(1, Protocol.CMD_GET_STATUS)
        assertEquals(2, Protocol.CMD_TOGGLE_PLAY_PAUSE)
        assertEquals(3, Protocol.CMD_VOLUME_DELTA)
        assertEquals(4, Protocol.CMD_TOGGLE_MUTE)
        assertEquals(5, Protocol.CMD_SEEK_DELTA)
        assertEquals(6, Protocol.CMD_GET_ART)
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
        assertEquals(7, Protocol.ERROR_ART_TOO_LARGE)
    }

    /** These are the C buffer sizes from §7, so they include the terminating NUL. */
    @Test
    fun `string budgets match the C buffers in protocol md section 7`() {
        assertEquals(60, Protocol.TITLE_MAX_BYTES)
        assertEquals(32, Protocol.DEVICE_NAME_MAX_BYTES)
        assertEquals(48, Protocol.ERROR_TEXT_MAX_BYTES)
    }

    /** §12.3, and the C side's `#define`s have to agree byte for byte. */
    @Test
    fun `album art limits and formats match protocol md section 12`() {
        assertEquals(64, Protocol.ART_MAX_EDGE)
        assertEquals(4096, Protocol.ART_MAX_BYTES)
        assertEquals(1, Protocol.ART_FORMAT_COLOR_8BIT)
        assertEquals(2, Protocol.ART_FORMAT_BW_1BIT)
        assertEquals(
            Protocol.ART_MAX_EDGE * Protocol.ART_MAX_EDGE,
            Protocol.ART_MAX_BYTES,
            "the budget is exactly a full-size 8-bit square, so the clamp cannot produce a refusal",
        )
    }
}
