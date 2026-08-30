package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** protocol.md §6.4 - a STATUS is a complete snapshot, clamped and truncated by the sender. */
class StatusCodecTest {

    private companion object {
        val UINT8_KEYS = listOf(
            Protocol.KEY_PROTOCOL_VERSION,
            Protocol.KEY_MESSAGE_TYPE,
            Protocol.KEY_CAST_CONNECTED,
            Protocol.KEY_PLAYBACK_STATE,
            Protocol.KEY_VOLUME_PERCENT,
            Protocol.KEY_MUTED,
            Protocol.KEY_ERROR_CODE,
        )
        val UINT32_KEYS = listOf(
            Protocol.KEY_REQUEST_ID,
            Protocol.KEY_POSITION_SECONDS,
            Protocol.KEY_DURATION_SECONDS,
            Protocol.KEY_ART_TOKEN,
        )
        val TEXT_KEYS = listOf(
            Protocol.KEY_TITLE,
            Protocol.KEY_DEVICE_NAME,
            Protocol.KEY_ERROR_TEXT,
        )

        /** U+1F355 SLICE OF PIZZA: a surrogate pair, 4 UTF-8 bytes. */
        const val PIZZA = "\uD83C\uDF55"
    }

    @Test
    fun `a status carries every phone to watch key and nothing else`() {
        val fields = StatusCodec.encode(sampleSnapshot(), requestId = 4L)
        assertEquals(COMPLETE_STATUS_KEYS, fields.keys)
        assertFalse(fields.containsKey(Protocol.KEY_COMMAND), "watch to phone keys must not echo")
        assertFalse(fields.containsKey(Protocol.KEY_ARGUMENT))
    }

    @Test
    fun `a status is stamped with the protocol version and the STATUS type`() {
        val fields = StatusCodec.encode(sampleSnapshot(), requestId = 4L)
        assertEquals(Protocol.VERSION, fields[Protocol.KEY_PROTOCOL_VERSION])
        assertEquals(Protocol.MSG_STATUS, fields[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(4L, fields[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `snapshot fields land on their keys`() {
        val fields = StatusCodec.encode(
            sampleSnapshot(
                connected = true,
                deviceName = "Kitchen Display",
                playbackState = PlaybackState.PAUSED,
                volumePercent = 37,
                muted = true,
                title = "Some Title",
                positionSeconds = 61L,
                durationSeconds = 3600L,
                errorCode = Protocol.ERROR_NO_MEDIA,
                errorText = "Nothing loaded",
            ),
            requestId = 1L,
        )

        assertEquals(1, fields[Protocol.KEY_CAST_CONNECTED])
        assertEquals("Kitchen Display", fields[Protocol.KEY_DEVICE_NAME])
        assertEquals(PlaybackState.PAUSED.code, fields[Protocol.KEY_PLAYBACK_STATE])
        assertEquals(37, fields[Protocol.KEY_VOLUME_PERCENT])
        assertEquals(1, fields[Protocol.KEY_MUTED])
        assertEquals("Some Title", fields[Protocol.KEY_TITLE])
        assertEquals(61L, fields[Protocol.KEY_POSITION_SECONDS])
        assertEquals(3600L, fields[Protocol.KEY_DURATION_SECONDS])
        assertEquals(Protocol.ERROR_NO_MEDIA, fields[Protocol.KEY_ERROR_CODE])
        assertEquals("Nothing loaded", fields[Protocol.KEY_ERROR_TEXT])
    }

    @Test
    fun `booleans are encoded as zero or one`() {
        val off = StatusCodec.encode(sampleSnapshot(connected = false, muted = false), 1L)
        assertEquals(0, off[Protocol.KEY_CAST_CONNECTED])
        assertEquals(0, off[Protocol.KEY_MUTED])

        val on = StatusCodec.encode(sampleSnapshot(connected = true, muted = true), 1L)
        assertEquals(1, on[Protocol.KEY_CAST_CONNECTED])
        assertEquals(1, on[Protocol.KEY_MUTED])
    }

    @Test
    fun `volume is clamped at zero and one hundred`() {
        val low = StatusCodec.encode(sampleSnapshot(volumePercent = -13), 1L)
        assertEquals(0, low[Protocol.KEY_VOLUME_PERCENT])

        val high = StatusCodec.encode(sampleSnapshot(volumePercent = 250), 1L)
        assertEquals(100, high[Protocol.KEY_VOLUME_PERCENT])
    }

    @Test
    fun `uint32 fields never go negative`() {
        val fields = StatusCodec.encode(
            sampleSnapshot(positionSeconds = -5L, durationSeconds = -1L),
            requestId = -1L,
        )
        assertEquals(0L, fields[Protocol.KEY_POSITION_SECONDS])
        assertEquals(0L, fields[Protocol.KEY_DURATION_SECONDS])
        assertEquals(0L, fields[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `uint32 fields are capped at the largest uint32`() {
        val fields = StatusCodec.encode(
            sampleSnapshot(positionSeconds = Long.MAX_VALUE, durationSeconds = Long.MAX_VALUE),
            requestId = Long.MAX_VALUE,
        )
        assertEquals(4_294_967_295L, fields[Protocol.KEY_POSITION_SECONDS])
        assertEquals(4_294_967_295L, fields[Protocol.KEY_DURATION_SECONDS])
        assertEquals(4_294_967_295L, fields[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `value types are the ones the app module maps onto PebbleDictionaryItem`() {
        val fields = StatusCodec.encode(sampleSnapshot(), requestId = 2L)

        for (key in UINT8_KEYS) {
            assertTrue(fields[key] is Int, "key $key should be a uint8 carried as an Int")
        }
        for (key in UINT32_KEYS) {
            assertTrue(fields[key] is Long, "key $key should be a uint32 carried as a Long")
        }
        for (key in TEXT_KEYS) {
            assertTrue(fields[key] is String, "key $key should be text")
        }
    }

    @Test
    fun `uint8 fields stay inside a uint8`() {
        val fields = StatusCodec.encode(sampleSnapshot(volumePercent = Int.MAX_VALUE), 1L)
        for (key in UINT8_KEYS) {
            val value = fields[key] as Int
            assertTrue(value in 0..255, "key $key was $value, which no uint8 can carry")
        }
    }

    // ---- Truncation, in bytes, on a code point boundary ---------------------------------

    @Test
    fun `the title is truncated to the C buffer minus its NUL`() {
        val fields = StatusCodec.encode(sampleSnapshot(title = "a".repeat(200)), 1L)
        val title = fields[Protocol.KEY_TITLE] as String
        assertEquals(Protocol.TITLE_MAX_BYTES - 1, title.utf8Size())
    }

    @Test
    fun `the device name is truncated to the C buffer minus its NUL`() {
        val fields = StatusCodec.encode(sampleSnapshot(deviceName = "b".repeat(200)), 1L)
        val deviceName = fields[Protocol.KEY_DEVICE_NAME] as String
        assertEquals(Protocol.DEVICE_NAME_MAX_BYTES - 1, deviceName.utf8Size())
    }

    @Test
    fun `the error text is truncated to the C buffer minus its NUL`() {
        val fields = StatusCodec.encode(sampleSnapshot(errorText = "c".repeat(200)), 1L)
        val errorText = fields[Protocol.KEY_ERROR_TEXT] as String
        assertEquals(Protocol.ERROR_TEXT_MAX_BYTES - 1, errorText.utf8Size())
    }

    @Test
    fun `a multi-byte title is truncated on a code point boundary and stays in budget`() {
        // 20 pizzas = 80 bytes, well past the 59-byte budget, and 59 is not a multiple of 4, so
        // a naive byte cut would land inside a sequence.
        val fields = StatusCodec.encode(sampleSnapshot(title = PIZZA.repeat(20)), 1L)
        val title = fields[Protocol.KEY_TITLE] as String

        assertTrue(title.utf8Size() <= Protocol.TITLE_MAX_BYTES - 1)
        assertEquals(56, title.utf8Size(), "14 whole pizzas fit in 59 bytes")
        assertTrue(title.isWellFormedUtf8())
    }

    @Test
    fun `a title that fits is untouched`() {
        val title = "Caf\u00E9 " + PIZZA
        val fields = StatusCodec.encode(sampleSnapshot(title = title), 1L)
        assertEquals(title, fields[Protocol.KEY_TITLE])
    }

    // ---- encodeError --------------------------------------------------------------------

    @Test
    fun `encodeError carries only the error overlay`() {
        val fields = StatusCodec.encodeError(Protocol.ERROR_NO_SESSION, "Pick a device", 8L)

        assertEquals(
            setOf(
                Protocol.KEY_PROTOCOL_VERSION,
                Protocol.KEY_MESSAGE_TYPE,
                Protocol.KEY_REQUEST_ID,
                Protocol.KEY_ERROR_CODE,
                Protocol.KEY_ERROR_TEXT,
            ),
            fields.keys,
        )
        assertEquals(Protocol.MSG_ERROR, fields[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NO_SESSION, fields[Protocol.KEY_ERROR_CODE])
        assertEquals("Pick a device", fields[Protocol.KEY_ERROR_TEXT])
        assertEquals(8L, fields[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `encodeError truncates its text`() {
        val fields = StatusCodec.encodeError(Protocol.ERROR_COMMAND_FAILED, "x".repeat(120), 1L)
        val text = fields[Protocol.KEY_ERROR_TEXT] as String
        assertEquals(Protocol.ERROR_TEXT_MAX_BYTES - 1, text.utf8Size())
    }

    @Test
    fun `an error overlaid on a status is still complete`() {
        val merged = StatusCodec.encode(sampleSnapshot(), 5L) +
            StatusCodec.encodeError(Protocol.ERROR_UNSUPPORTED, "Unsupported command", 5L)

        assertEquals(COMPLETE_STATUS_KEYS, merged.keys)
        assertEquals(Protocol.ERROR_UNSUPPORTED, merged[Protocol.KEY_ERROR_CODE])
        assertEquals("Living Room TV", merged[Protocol.KEY_DEVICE_NAME], "the snapshot survives")
    }

    // ---- §12.1 the artwork token ---------------------------------------------------------

    @Test
    fun `every status carries the artwork token`() {
        val fields = StatusCodec.encode(sampleSnapshot(artToken = 4242L), requestId = 1L)
        assertEquals(4242L, fields[Protocol.KEY_ART_TOKEN])
    }

    @Test
    fun `no artwork is the token zero, not a missing key`() {
        // §6.4 - a STATUS is a complete snapshot, so "no artwork" still occupies its key and the
        // watch can compare it with the token it holds without merging a stale field.
        val fields = StatusCodec.encode(sampleSnapshot(artToken = 0L), requestId = 1L)
        assertTrue(fields.containsKey(Protocol.KEY_ART_TOKEN))
        assertEquals(0L, fields[Protocol.KEY_ART_TOKEN])
    }

    @Test
    fun `the artwork token is carried as a uint32`() {
        val negative = StatusCodec.encode(sampleSnapshot(artToken = -1L), 1L)
        assertEquals(0L, negative[Protocol.KEY_ART_TOKEN])

        val huge = StatusCodec.encode(sampleSnapshot(artToken = Long.MAX_VALUE), 1L)
        assertEquals(4_294_967_295L, huge[Protocol.KEY_ART_TOKEN])
    }

    @Test
    fun `the error overlay does not touch the artwork token`() {
        // encodeError is a partial overlay (§11.1): blanking the token here would make the watch
        // re-fetch an image it already has every time anything went wrong.
        val fields = StatusCodec.encodeError(Protocol.ERROR_NO_SESSION, "Pick a device", 8L)
        assertFalse(fields.containsKey(Protocol.KEY_ART_TOKEN))
    }
}
