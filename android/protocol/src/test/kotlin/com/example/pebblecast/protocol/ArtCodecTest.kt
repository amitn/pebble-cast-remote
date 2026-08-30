package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * protocol.md §12.5, the Kotlin column: quantisation, 1-bit packing, payload size, the edge
 * clamp and the aspect ratio, refusal instead of truncation, and chunking that a watch can
 * reassemble byte for byte.
 */
class ArtCodecTest {

    private companion object {
        const val BLACK = 0x000000
        const val WHITE = 0xFFFFFF
    }

    private fun encoded(
        source: ArtSource,
        maxEdge: Int,
        format: Int,
        maxBytes: Int = Protocol.ART_MAX_BYTES,
    ): ArtPayload =
        assertInstanceOf(
            ArtResult.Ok::class.java,
            ArtCodec.encode(source, maxEdge, format, maxBytes),
        ).payload

    private fun failure(
        source: ArtSource,
        maxEdge: Int,
        format: Int,
        maxBytes: Int = Protocol.ART_MAX_BYTES,
    ): ArtResult.Failure =
        assertInstanceOf(
            ArtResult.Failure::class.java,
            ArtCodec.encode(source, maxEdge, format, maxBytes),
        )

    /** The payload as unsigned ints, because a Kotlin Byte is signed and 0xC0 reads as -64. */
    private fun ArtPayload.unsigned(): List<Int> = bytes.map { it.toInt() and 0xFF }

    // ---- §12.2 format 1: quantising 8-bit RGB into a GColor8 ----------------------------

    @Test
    fun `each channel quantises from 8 bits to 2 at both extremes`() {
        // The property that matters: 0 stays 0 and 255 stays 3. A quantiser that rounded 255 up
        // to 4 would overflow into the next channel's bits.
        assertEquals(0xC0, ArtCodec.gColor8(BLACK), "black is opaque, all channels 0")
        assertEquals(0xFF, ArtCodec.gColor8(WHITE), "white is opaque, all channels 3")
    }

    @Test
    fun `a channel is quantised at every two-bit boundary`() {
        val expected = mapOf(0 to 0, 63 to 0, 64 to 1, 127 to 1, 128 to 2, 191 to 2, 192 to 3, 255 to 3)
        for ((value, level) in expected) {
            assertEquals(level, (ArtCodec.gColor8(value shl 16) shr 4) and 0x3, "red $value")
            assertEquals(level, (ArtCodec.gColor8(value shl 8) shr 2) and 0x3, "green $value")
            assertEquals(level, ArtCodec.gColor8(value) and 0x3, "blue $value")
        }
    }

    @Test
    fun `a colour lands on its own channel and stays opaque`() {
        assertEquals(0xF0, ArtCodec.gColor8(0xFF0000), "pure red")
        assertEquals(0xCC, ArtCodec.gColor8(0x00FF00), "pure green")
        assertEquals(0xC3, ArtCodec.gColor8(0x0000FF), "pure blue")
        for (rgb in listOf(BLACK, WHITE, 0x123456, 0x00FF00, 0x7F7F7F)) {
            assertEquals(0xC0, ArtCodec.gColor8(rgb) and 0xC0, "alpha bits are always 3")
        }
    }

    @Test
    fun `an encoded image is one GColor8 byte per pixel with no row padding`() {
        // 3 pixels wide: if this format padded rows the payload would be 3 bytes taller.
        val source = TestArtSource(3, 2) { x, _ -> 0xFF000000.toInt() or if (x == 0) WHITE else BLACK }

        val payload = encoded(source, maxEdge = 64, format = Protocol.ART_FORMAT_COLOR_8BIT)

        assertEquals(6, payload.totalBytes)
        assertEquals(listOf(0xFF, 0xC0, 0xC0, 0xFF, 0xC0, 0xC0), payload.unsigned())
    }

    @Test
    fun `the alpha of the source is ignored - a transparent pixel is still opaque`() {
        val source = TestArtSource(1, 1) { _, _ -> 0x00FFFFFF }
        assertEquals(listOf(0xFF), encoded(source, 64, Protocol.ART_FORMAT_COLOR_8BIT).unsigned())
    }

    // ---- §12.2 format 2: one bit per pixel, MSB first, rows padded to a byte -------------

    @Test
    fun `1-bit rows are padded to a whole byte when the width is not a multiple of 8`() {
        // 12 wide: 1.5 bytes of pixels, so every row must still occupy 2 whole bytes.
        val source = solidArt(12, 2, WHITE)

        val payload = encoded(source, 64, Protocol.ART_FORMAT_BW_1BIT)

        assertEquals(4, payload.totalBytes, "2 rows x ceil(12/8) bytes")
        // The 4 bits past the last pixel of each row are padding and stay 0.
        assertEquals(listOf(0xFF, 0xF0, 0xFF, 0xF0), payload.unsigned())
    }

    @Test
    fun `1-bit packing is MSB first`() {
        val source = TestArtSource(12, 1) { x, _ -> 0xFF000000.toInt() or if (x == 0) WHITE else BLACK }
        assertEquals(listOf(0x80, 0x00), encoded(source, 64, Protocol.ART_FORMAT_BW_1BIT).unsigned())

        val ninth = TestArtSource(12, 1) { x, _ -> 0xFF000000.toInt() or if (x == 8) WHITE else BLACK }
        assertEquals(listOf(0x00, 0x80), encoded(ninth, 64, Protocol.ART_FORMAT_BW_1BIT).unsigned())
    }

    @Test
    fun `a white pixel at the end of a row does not leak into the next row`() {
        // The classic padding bug: packing the bitmap as one continuous bit stream would put
        // row 1's first pixel in row 0's padding and shift every row after it.
        val source = TestArtSource(12, 2) { _, y -> 0xFF000000.toInt() or if (y == 0) WHITE else BLACK }

        val payload = encoded(source, 64, Protocol.ART_FORMAT_BW_1BIT)

        assertEquals(listOf(0xFF, 0xF0, 0x00, 0x00), payload.unsigned())
    }

    @Test
    fun `1 is white and 0 is black`() {
        assertEquals(listOf(0x80), encoded(solidArt(1, 1, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT).unsigned())
        assertEquals(listOf(0x00), encoded(solidArt(1, 1, BLACK), 64, Protocol.ART_FORMAT_BW_1BIT).unsigned())
    }

    @Test
    fun `an exact multiple of 8 needs no padding at all`() {
        val payload = encoded(solidArt(16, 3, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT)
        assertEquals(6, payload.totalBytes)
        assertTrue(payload.unsigned().all { it == 0xFF }, "no padding bits to leave clear")
    }

    // ---- §12.2 payload size, both formats ------------------------------------------------

    @Test
    fun `payload size is width times height for the 8-bit format`() {
        assertEquals(1200, ArtCodec.payloadBytes(40, 30, Protocol.ART_FORMAT_COLOR_8BIT))
        assertEquals(4096, ArtCodec.payloadBytes(64, 64, Protocol.ART_FORMAT_COLOR_8BIT))
        assertEquals(1, ArtCodec.payloadBytes(1, 1, Protocol.ART_FORMAT_COLOR_8BIT))
    }

    @Test
    fun `payload size is height times the padded row stride for the 1-bit format`() {
        assertEquals(10, ArtCodec.payloadBytes(12, 5, Protocol.ART_FORMAT_BW_1BIT), "ceil(12/8)=2")
        assertEquals(5, ArtCodec.payloadBytes(8, 5, Protocol.ART_FORMAT_BW_1BIT), "ceil(8/8)=1")
        assertEquals(5, ArtCodec.payloadBytes(1, 5, Protocol.ART_FORMAT_BW_1BIT), "a 1px row is a byte")
        assertEquals(512, ArtCodec.payloadBytes(64, 64, Protocol.ART_FORMAT_BW_1BIT))
    }

    @Test
    fun `the size the watch can compute up front is the size it actually receives`() {
        // §12.2: "the exact payload size is known before the first chunk", which is what lets the
        // watch refuse an allocation before allocating anything.
        for (format in listOf(Protocol.ART_FORMAT_COLOR_8BIT, Protocol.ART_FORMAT_BW_1BIT)) {
            for ((w, h) in listOf(1 to 1, 3 to 7, 12 to 5, 64 to 64, 17 to 33)) {
                val payload = encoded(solidArt(w, h, WHITE), 64, format)
                assertEquals(
                    ArtCodec.payloadBytes(payload.width, payload.height, format),
                    payload.totalBytes,
                    "${w}x$h in format $format",
                )
            }
        }
    }

    // ---- §12.3 edge clamp and aspect ratio -----------------------------------------------

    @Test
    fun `a request above ART_MAX_EDGE is clamped, not refused`() {
        assertEquals(Protocol.ART_MAX_EDGE, ArtCodec.clampEdge(200))
        assertEquals(Protocol.ART_MAX_EDGE, ArtCodec.clampEdge(Int.MAX_VALUE))
        assertEquals(64, ArtCodec.clampEdge(64))
        assertEquals(20, ArtCodec.clampEdge(20))
    }

    @Test
    fun `an absent or nonsensical edge means no preference, so the maximum`() {
        // §1: an absent ARGUMENT decodes as 0, and there is no useful 0-pixel image.
        assertEquals(Protocol.ART_MAX_EDGE, ArtCodec.clampEdge(0))
        assertEquals(Protocol.ART_MAX_EDGE, ArtCodec.clampEdge(-5))
    }

    @Test
    fun `an oversized request is encoded at the clamped edge`() {
        val payload = encoded(solidArt(600, 300, WHITE), maxEdge = 200, format = Protocol.ART_FORMAT_BW_1BIT)

        assertEquals(64, payload.width, "clamped to ART_MAX_EDGE, never 200")
        assertEquals(32, payload.height)
    }

    @Test
    fun `downscaling preserves the aspect ratio`() {
        // A 200x228 cover for an Emery asking for its longest edge.
        assertEquals(ArtSize(56, 64), ArtCodec.fitSize(200, 228, 64))
        assertEquals(ArtSize(64, 32), ArtCodec.fitSize(1000, 500, 64))
        assertEquals(ArtSize(32, 16), ArtCodec.fitSize(1000, 500, 32))
        assertEquals(ArtSize(64, 64), ArtCodec.fitSize(640, 640, 64))
        assertEquals(ArtSize(64, 21), ArtCodec.fitSize(100, 33, 64), "33*64/100 = 21.12")
    }

    @Test
    fun `a very thin image keeps at least one pixel on its short edge`() {
        assertEquals(ArtSize(64, 1), ArtCodec.fitSize(1000, 3, 64), "3*64/1000 rounds to 0")
        assertEquals(ArtSize(1, 64), ArtCodec.fitSize(3, 1000, 64))
    }

    @Test
    fun `an image already inside the edge is sent at its own size`() {
        assertEquals(ArtSize(10, 8), ArtCodec.fitSize(10, 8, 64))
        assertEquals(ArtSize(64, 64), ArtCodec.fitSize(64, 64, 64))
        val payload = encoded(solidArt(10, 8, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)
        assertEquals(10, payload.width)
        assertEquals(8, payload.height)
    }

    @Test
    fun `a scaled image never exceeds the requested edge on either side`() {
        for ((w, h) in listOf(1000 to 700, 700 to 1000, 65 to 65, 4000 to 3, 300 to 300)) {
            for (edge in listOf(1, 7, 32, 64, 500)) {
                val size = ArtCodec.fitSize(w, h, edge)
                val limit = ArtCodec.clampEdge(edge)
                assertTrue(size.width in 1..limit, "${w}x$h at $edge gave width ${size.width}")
                assertTrue(size.height in 1..limit, "${w}x$h at $edge gave height ${size.height}")
            }
        }
    }

    @Test
    fun `a downscale averages the pixels it covers rather than dropping colour`() {
        // Left half white, right half black, halved: every destination pixel covers one source
        // pixel of each side of the split only at the seam, so the halves stay separated.
        val source = TestArtSource(4, 1) { x, _ -> 0xFF000000.toInt() or if (x < 2) WHITE else BLACK }
        val payload = encoded(source, maxEdge = 2, format = Protocol.ART_FORMAT_COLOR_8BIT)

        assertEquals(2, payload.width)
        assertEquals(listOf(0xFF, 0xC0), payload.unsigned())
    }

    // ---- §12.3 refusal instead of truncation ---------------------------------------------

    @Test
    fun `a full-size 8-bit image is exactly ART_MAX_BYTES and is allowed`() {
        // 64 x 64 x 1 byte = 4096. The clamp and the byte budget are the same number on purpose;
        // the boundary must be inclusive or the largest legal image would be unsendable.
        val payload = encoded(solidArt(640, 640, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)
        assertEquals(Protocol.ART_MAX_BYTES, payload.totalBytes)
    }

    @Test
    fun `a payload over the budget is refused with ERROR_ART_TOO_LARGE`() {
        val failure = failure(solidArt(640, 640, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT, maxBytes = 1024)

        assertEquals(Protocol.ERROR_ART_TOO_LARGE, failure.errorCode)
        assertTrue(failure.reason.isNotBlank(), "the watch needs words")
        assertTrue(
            failure.reason.toByteArray(Charsets.UTF_8).size <= Protocol.ERROR_TEXT_MAX_BYTES - 1,
            "the reason has to fit ERROR_TEXT",
        )
    }

    @Test
    fun `an over-budget image is refused, never truncated to fit`() {
        // The whole point of §12.3: one byte over the budget yields no payload at all, rather
        // than an ArtResult.Ok carrying a payload cut to fit.
        val result = ArtCodec.encode(solidArt(64, 64, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT, maxBytes = 4095)

        assertTrue(result is ArtResult.Failure, "a truncated image is worse than no image")
        assertEquals(Protocol.ERROR_ART_TOO_LARGE, (result as ArtResult.Failure).errorCode)
    }

    @Test
    fun `the budget boundary is inclusive on both formats`() {
        val exact = encoded(solidArt(12, 5, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT, maxBytes = 10)
        assertEquals(10, exact.totalBytes)

        assertEquals(
            Protocol.ERROR_ART_TOO_LARGE,
            failure(solidArt(12, 5, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT, maxBytes = 9).errorCode,
        )
    }

    @Test
    fun `a smaller edge is how a caller gets under a tight budget`() {
        // 32 x 32 = 1024 bytes: the same source that was refused at 64 fits when the watch asks
        // for less, which is why the edge is a request parameter and not a constant.
        val payload = encoded(solidArt(640, 640, WHITE), 32, Protocol.ART_FORMAT_COLOR_8BIT, maxBytes = 1024)
        assertEquals(1024, payload.totalBytes)
    }

    // ---- Encode failures that are not about size -----------------------------------------

    @Test
    fun `a format this revision does not define is unsupported`() {
        for (format in listOf(0, 3, 255, -1)) {
            assertEquals(
                Protocol.ERROR_UNSUPPORTED,
                failure(solidArt(8, 8, WHITE), 64, format).errorCode,
                "format $format",
            )
        }
    }

    @Test
    fun `a source with no pixels fails cleanly instead of throwing`() {
        assertEquals(
            Protocol.ERROR_COMMAND_FAILED,
            failure(TestArtSource(0, 0) { _, _ -> 0 }, 64, Protocol.ART_FORMAT_COLOR_8BIT).errorCode,
        )
    }

    // ---- §12.1 chunking -------------------------------------------------------------------

    private fun reassemble(chunks: List<Map<Int, Any>>): ByteArray {
        val total = (chunks.first()[Protocol.KEY_ART_TOTAL_BYTES] as Long).toInt()
        val out = ByteArray(total)
        var expectedOffset = 0L
        for (chunk in chunks) {
            val offset = chunk[Protocol.KEY_ART_OFFSET] as Long
            assertEquals(expectedOffset, offset, "chunks must arrive in ascending, gapless order")
            val data = chunk[Protocol.KEY_ART_DATA] as ByteArray
            assertTrue(offset + data.size <= total, "a chunk must never overrun ART_TOTAL_BYTES")
            data.copyInto(out, offset.toInt())
            expectedOffset = offset + data.size
        }
        assertEquals(total.toLong(), expectedOffset, "the chunks must account for every byte")
        return out
    }

    @Test
    fun `chunks reassemble byte for byte into the original payload`() {
        val payload = encoded(
            TestArtSource(64, 64) { x, y -> 0xFF000000.toInt() or (x * 4 shl 16) or (y * 4 shl 8) or (x xor y) },
            64,
            Protocol.ART_FORMAT_COLOR_8BIT,
        )

        val chunks = ArtCodec.chunk(payload, token = 42L, requestId = 9L, maxDataBytes = 100)

        assertEquals(41, chunks.size, "ceil(4096 / 100)")
        assertArrayEquals(payload.bytes, reassemble(chunks))
    }

    @Test
    fun `every chunk but the last is full and the last is the remainder`() {
        val payload = encoded(solidArt(64, 64, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)

        val chunks = ArtCodec.chunk(payload, token = 1L, requestId = 1L, maxDataBytes = 100)

        for (chunk in chunks.dropLast(1)) {
            assertEquals(100, (chunk[Protocol.KEY_ART_DATA] as ByteArray).size)
        }
        assertEquals(96, (chunks.last()[Protocol.KEY_ART_DATA] as ByteArray).size, "4096 = 40*100 + 96")
    }

    @Test
    fun `a payload that divides evenly leaves no short chunk`() {
        val payload = encoded(solidArt(64, 64, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT)
        assertEquals(512, payload.totalBytes)

        val chunks = ArtCodec.chunk(payload, token = 1L, requestId = 1L, maxDataBytes = 128)

        assertEquals(4, chunks.size)
        assertTrue(chunks.all { (it[Protocol.KEY_ART_DATA] as ByteArray).size == 128 })
        assertArrayEquals(payload.bytes, reassemble(chunks))
    }

    @Test
    fun `a payload smaller than the budget is a single chunk`() {
        val payload = encoded(solidArt(4, 4, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)

        val chunks = ArtCodec.chunk(payload, token = 3L, requestId = 4L, maxDataBytes = 1024)

        assertEquals(1, chunks.size)
        assertEquals(0L, chunks.single()[Protocol.KEY_ART_OFFSET])
        assertArrayEquals(payload.bytes, chunks.single()[Protocol.KEY_ART_DATA] as ByteArray)
    }

    @Test
    fun `a one byte budget still reassembles - the watch decides the inbox size, not the phone`() {
        val payload = encoded(solidArt(3, 3, 0x804020), 64, Protocol.ART_FORMAT_COLOR_8BIT)

        val chunks = ArtCodec.chunk(payload, token = 5L, requestId = 6L, maxDataBytes = 1)

        assertEquals(9, chunks.size)
        assertArrayEquals(payload.bytes, reassemble(chunks))
    }

    @Test
    fun `every chunk carries the whole header the watch needs`() {
        val payload = encoded(solidArt(12, 5, WHITE), 64, Protocol.ART_FORMAT_BW_1BIT)

        val chunks = ArtCodec.chunk(payload, token = 77L, requestId = 8L, maxDataBytes = 4)

        assertTrue(chunks.size > 1, "this test is only meaningful with several chunks")
        for (chunk in chunks) {
            assertEquals(ART_CHUNK_KEYS, chunk.keys)
            assertEquals(Protocol.VERSION, chunk[Protocol.KEY_PROTOCOL_VERSION])
            assertEquals(Protocol.MSG_ART_CHUNK, chunk[Protocol.KEY_MESSAGE_TYPE])
            assertEquals(8L, chunk[Protocol.KEY_REQUEST_ID])
            // Every chunk repeats the token, so a chunk from an abandoned transfer is
            // recognisable and droppable on its own (§12.3).
            assertEquals(77L, chunk[Protocol.KEY_ART_TOKEN])
            assertEquals(10L, chunk[Protocol.KEY_ART_TOTAL_BYTES])
            assertEquals(12, chunk[Protocol.KEY_ART_WIDTH])
            assertEquals(5, chunk[Protocol.KEY_ART_HEIGHT])
            assertEquals(Protocol.ART_FORMAT_BW_1BIT, chunk[Protocol.KEY_ART_FORMAT])
        }
    }

    @Test
    fun `chunk value types are the ones the app module maps onto PebbleDictionaryItem`() {
        val payload = encoded(solidArt(8, 8, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)

        val chunk = ArtCodec.chunk(payload, token = 1L, requestId = 2L, maxDataBytes = 64).single()

        for (key in listOf(
            Protocol.KEY_REQUEST_ID,
            Protocol.KEY_ART_TOKEN,
            Protocol.KEY_ART_TOTAL_BYTES,
            Protocol.KEY_ART_OFFSET,
        )) {
            assertTrue(chunk[key] is Long, "key $key is a uint32 carried as a Long")
        }
        for (key in listOf(
            Protocol.KEY_PROTOCOL_VERSION,
            Protocol.KEY_MESSAGE_TYPE,
            Protocol.KEY_ART_WIDTH,
            Protocol.KEY_ART_HEIGHT,
            Protocol.KEY_ART_FORMAT,
        )) {
            assertTrue(chunk[key] is Int, "key $key is a uint8 carried as an Int")
        }
        assertTrue(chunk[Protocol.KEY_ART_DATA] is ByteArray)
    }

    @Test
    fun `a chunk owns its bytes, so mutating one cannot corrupt the payload`() {
        val payload = encoded(solidArt(4, 4, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)
        val chunk = ArtCodec.chunk(payload, 1L, 1L, 16).single()

        (chunk[Protocol.KEY_ART_DATA] as ByteArray)[0] = 0

        assertEquals(0xFF, payload.bytes[0].toInt() and 0xFF)
    }

    @Test
    fun `a non-positive chunk budget is a programming error, not a silent empty list`() {
        val payload = encoded(solidArt(4, 4, WHITE), 64, Protocol.ART_FORMAT_COLOR_8BIT)
        assertThrows(IllegalArgumentException::class.java) { ArtCodec.chunk(payload, 1L, 1L, 0) }
        assertThrows(IllegalArgumentException::class.java) { ArtCodec.chunk(payload, 1L, 1L, -8) }
    }
}
