package com.example.pebblecast.protocol

/**
 * A rectangle of pixels the phone wants to send to the watch (protocol.md §12).
 *
 * Deliberately NOT an Android `Bitmap`: this module has no Android dependency, so the app module
 * wraps whatever it loaded — a `Bitmap`, an `Image`, a decoded byte array — in three lines of
 * adapter and [ArtCodec] stays testable on a bare JDK.
 *
 * [argb] returns one pixel as `0xAARRGGBB`, the packed layout `Bitmap.getPixel` already uses.
 * Alpha is ignored: §12.2 format 1 emits an opaque `GColor8` and format 2 is one bit per pixel,
 * so neither has anywhere to put it. Coordinates are always inside `0 until width` /
 * `0 until height`; an implementation need not bounds-check.
 */
interface ArtSource {
    val width: Int
    val height: Int
    fun argb(x: Int, y: Int): Int
}

/** The size an image was rendered at, in pixels. Both edges are ≥ 1 and ≤ [Protocol.ART_MAX_EDGE]. */
data class ArtSize(val width: Int, val height: Int)

/**
 * A whole encoded image, ready to be split into `ART_CHUNK` messages by [ArtCodec.chunk].
 *
 * [bytes] is the complete payload: `width × height` for [Protocol.ART_FORMAT_COLOR_8BIT], or
 * `height × ceil(width / 8)` for [Protocol.ART_FORMAT_BW_1BIT] (§12.2). It is never truncated —
 * a payload that does not fit the budget is an [ArtResult.Failure] instead (§12.3).
 */
class ArtPayload(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val format: Int,
) {
    /** What goes in `ART_TOTAL_BYTES`. */
    val totalBytes: Int get() = bytes.size

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is ArtPayload && width == other.width && height == other.height &&
                format == other.format && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int =
        (((width * 31) + height) * 31 + format) * 31 + bytes.contentHashCode()

    override fun toString(): String =
        "ArtPayload(${width}x$height, format=$format, ${bytes.size} bytes)"
}

/** The outcome of [ArtCodec.encode]: a payload, or an `ERROR_*` code the router can send back. */
sealed interface ArtResult {

    data class Ok(val payload: ArtPayload) : ArtResult

    /**
     * [errorCode] is a `Protocol.ERROR_*` value — [Protocol.ERROR_ART_TOO_LARGE] when the image
     * would not fit the byte budget (§12.3), [Protocol.ERROR_UNSUPPORTED] for a format this
     * revision does not define, [Protocol.ERROR_COMMAND_FAILED] for a source that is not an
     * image at all. [reason] is short text that fits the watch's 48-byte ERROR_TEXT.
     */
    data class Failure(val errorCode: Int, val reason: String) : ArtResult
}

/**
 * Turns a pixel source into the raw payload of protocol.md §12.2 — scale, quantise, pack — and
 * splits it into `ART_CHUNK` field maps.
 *
 * Pure and allocation-honest: no compression, no PNG, no decoder on the watch side. The size of
 * the whole payload is known from the width, the height and the format alone ([payloadBytes]),
 * which is exactly why the watch can refuse an allocation before anything is allocated.
 */
object ArtCodec {

    /** Rec. 601 luma weights ×1000, for the 1-bit threshold. */
    private const val LUMA_R = 299
    private const val LUMA_G = 587
    private const val LUMA_B = 114

    /** Mid-grey. At or above this a pixel is white (`1`) in [Protocol.ART_FORMAT_BW_1BIT]. */
    private const val WHITE_THRESHOLD = 128

    /**
     * The edge the watch actually gets, from the edge it asked for (`ARGUMENT`, §12.1).
     *
     * Above [Protocol.ART_MAX_EDGE] is clamped rather than refused (§12.3). Zero or negative is
     * the watch omitting `ARGUMENT` — §1 says an absent argument is 0 — and there is no useful
     * 0-pixel image, so it is read as "no preference" and answered at the maximum edge.
     */
    fun clampEdge(requestedMaxEdge: Int): Int =
        if (requestedMaxEdge <= 0) Protocol.ART_MAX_EDGE
        else requestedMaxEdge.coerceAtMost(Protocol.ART_MAX_EDGE)

    /**
     * The size [sourceWidth] × [sourceHeight] is rendered at for a request of
     * [requestedMaxEdge], preserving the aspect ratio.
     *
     * The longer edge becomes the clamped edge and the shorter one is scaled to match, rounded to
     * nearest and floored at 1 pixel, so a 1000×3 banner still has a row. An image already inside
     * the edge is left alone: upscaling on the phone would spend radio time on no extra detail.
     */
    fun fitSize(sourceWidth: Int, sourceHeight: Int, requestedMaxEdge: Int): ArtSize {
        val edge = clampEdge(requestedMaxEdge)
        val longest = maxOf(sourceWidth, sourceHeight)
        if (longest <= edge) return ArtSize(sourceWidth.coerceAtLeast(1), sourceHeight.coerceAtLeast(1))

        return if (sourceWidth >= sourceHeight) {
            ArtSize(edge, scaleEdge(sourceHeight, edge, longest))
        } else {
            ArtSize(scaleEdge(sourceWidth, edge, longest), edge)
        }
    }

    /** [other] × [edge] / [longest], rounded to nearest, never below 1. */
    private fun scaleEdge(other: Int, edge: Int, longest: Int): Int =
        ((other.toLong() * edge + longest / 2) / longest).toInt().coerceAtLeast(1)

    /**
     * Bytes a [width] × [height] image occupies in [format] (§12.2): `width × height` for the
     * 8-bit format, `height × ceil(width / 8)` for the 1-bit one, whose rows are padded to a
     * whole byte. Returns 0 for an unknown format, which no caller may send.
     */
    fun payloadBytes(width: Int, height: Int, format: Int): Int = when (format) {
        Protocol.ART_FORMAT_COLOR_8BIT -> width * height
        Protocol.ART_FORMAT_BW_1BIT -> height * rowStride(width)
        else -> 0
    }

    /** Bytes per row in [Protocol.ART_FORMAT_BW_1BIT]: `ceil(width / 8)` (§12.2). */
    fun rowStride(width: Int): Int = (width + 7) / 8

    /**
     * Renders [source] for a `CMD_GET_ART` asking for [requestedMaxEdge] pixels in [format].
     *
     * [maxBytes] is the budget the payload has to fit, [Protocol.ART_MAX_BYTES] by default.
     * A caller that knows the watch has less room to spare — a small inbox, a tight heap (§12.3)
     * — passes a smaller one; the answer is then [Protocol.ERROR_ART_TOO_LARGE] rather than a
     * torn image, because "a truncated image is worse than no image".
     *
     * Downscaling is a box average of the source pixels covered by each destination pixel, so a
     * 640×640 cover reduced to 64×64 keeps its colours instead of sampling one pixel in a
     * hundred. At 1:1 every box is one pixel, so a source small enough to send untouched is
     * quantised exactly.
     */
    fun encode(
        source: ArtSource,
        requestedMaxEdge: Int,
        format: Int,
        maxBytes: Int = Protocol.ART_MAX_BYTES,
    ): ArtResult {
        if (format != Protocol.ART_FORMAT_COLOR_8BIT && format != Protocol.ART_FORMAT_BW_1BIT) {
            return ArtResult.Failure(Protocol.ERROR_UNSUPPORTED, "Unsupported art format")
        }
        if (source.width <= 0 || source.height <= 0) {
            return ArtResult.Failure(Protocol.ERROR_COMMAND_FAILED, "No artwork")
        }

        val size = fitSize(source.width, source.height, requestedMaxEdge)

        // Checked BEFORE a single byte is allocated (§12.2): the size is a pure function of the
        // width, the height and the format, so an image that cannot fit is refused for free.
        val total = payloadBytes(size.width, size.height, format)
        if (total > maxBytes) {
            return ArtResult.Failure(Protocol.ERROR_ART_TOO_LARGE, "Artwork too large")
        }

        val bytes = when (format) {
            Protocol.ART_FORMAT_COLOR_8BIT -> packColor8(source, size)
            else -> packBw1(source, size)
        }
        return ArtResult.Ok(ArtPayload(bytes, size.width, size.height, format))
    }

    /** §12.2 format 1: one `GColor8` per pixel, row-major, no row padding. */
    private fun packColor8(source: ArtSource, size: ArtSize): ByteArray {
        val out = ByteArray(size.width * size.height)
        var i = 0
        for (y in 0 until size.height) {
            for (x in 0 until size.width) {
                out[i++] = gColor8(sampleRgb(source, size, x, y)).toByte()
            }
        }
        return out
    }

    /** §12.2 format 2: one bit per pixel, MSB first, every row padded out to a whole byte. */
    private fun packBw1(source: ArtSource, size: ArtSize): ByteArray {
        val stride = rowStride(size.width)
        val out = ByteArray(size.height * stride)
        for (y in 0 until size.height) {
            val rowStart = y * stride
            for (x in 0 until size.width) {
                if (!isWhite(sampleRgb(source, size, x, y))) continue
                // MSB first: pixel 0 of a row is bit 7 of its first byte. The bits past the last
                // pixel of a row stay 0 — the padding is black, never the next row's first pixel.
                val index = rowStart + (x shr 3)
                out[index] = (out[index].toInt() or (0x80 ushr (x and 7))).toByte()
            }
        }
        return out
    }

    /**
     * The averaged colour of the source pixels that destination pixel ([x], [y]) covers, packed
     * as `0xRRGGBB`. One source pixel when nothing is being scaled.
     */
    private fun sampleRgb(source: ArtSource, size: ArtSize, x: Int, y: Int): Int {
        val x0 = (x.toLong() * source.width / size.width).toInt()
        val x1 = (((x + 1).toLong() * source.width / size.width).toInt()).coerceAtLeast(x0 + 1)
        val y0 = (y.toLong() * source.height / size.height).toInt()
        val y1 = (((y + 1).toLong() * source.height / size.height).toInt()).coerceAtLeast(y0 + 1)

        var r = 0L
        var g = 0L
        var b = 0L
        var count = 0
        for (sy in y0 until minOf(y1, source.height)) {
            for (sx in x0 until minOf(x1, source.width)) {
                val pixel = source.argb(sx, sy)
                r += (pixel ushr 16) and 0xFF
                g += (pixel ushr 8) and 0xFF
                b += pixel and 0xFF
                count++
            }
        }
        if (count == 0) return 0
        return (((r / count).toInt() and 0xFF) shl 16) or
            (((g / count).toInt() and 0xFF) shl 8) or
            ((b / count).toInt() and 0xFF)
    }

    /**
     * One `0xRRGGBB` as an opaque Pebble `GColor8` (§12.2): `0xC0 or (r shl 4) or (g shl 2) or b`
     * with each channel quantised from 8 bits to 2.
     *
     * The quantisation is `value shr 6`, the same truncation Pebble's own `GColorFromRGB` does:
     * it maps 0 → 0 and 255 → 3, i.e. black stays black and white stays white, which is the
     * property that matters — a rounding quantiser that turned 255 into 4 would overflow into the
     * next channel.
     */
    internal fun gColor8(rgb: Int): Int {
        val r = ((rgb ushr 16) and 0xFF) shr 6
        val g = ((rgb ushr 8) and 0xFF) shr 6
        val b = (rgb and 0xFF) shr 6
        return 0xC0 or (r shl 4) or (g shl 2) or b
    }

    /** True when `0xRRGGBB` is closer to white than to black, by Rec. 601 luma. */
    internal fun isWhite(rgb: Int): Boolean {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return (r * LUMA_R + g * LUMA_G + b * LUMA_B) / 1000 >= WHITE_THRESHOLD
    }

    /**
     * Splits [payload] into the `ART_CHUNK` field maps of §12.1, at most [maxDataBytes] of
     * `ART_DATA` each.
     *
     * Chunks come out in ascending [Protocol.KEY_ART_OFFSET] order, each carrying the token, the
     * total, the width, the height and the format, so a watch that missed the first one can still
     * tell what it is assembling — and so a chunk from a transfer the watch has already
     * abandoned is droppable on its token alone (§12.3). Every chunk but the last carries exactly
     * [maxDataBytes]; the last carries the remainder, which is shorter unless the total divides
     * evenly. The offsets and lengths therefore account for every byte of the payload exactly
     * once, with no gap and no overrun.
     *
     * [maxDataBytes] is the *data* budget, not the message budget: the app module works it out
     * from the inbox size the watch reported, minus the other keys' overhead (§12.3 — "the phone
     * must not assume a fixed inbox").
     */
    fun chunk(
        payload: ArtPayload,
        token: Long,
        requestId: Long,
        maxDataBytes: Int,
    ): List<Map<Int, Any>> {
        require(maxDataBytes > 0) { "maxDataBytes must be positive, was $maxDataBytes" }

        val chunks = ArrayList<Map<Int, Any>>((payload.totalBytes + maxDataBytes - 1) / maxDataBytes)
        var offset = 0
        while (offset < payload.totalBytes) {
            val end = minOf(offset + maxDataBytes, payload.totalBytes)
            chunks += mapOf(
                Protocol.KEY_PROTOCOL_VERSION to Protocol.VERSION,
                Protocol.KEY_MESSAGE_TYPE to Protocol.MSG_ART_CHUNK,
                Protocol.KEY_REQUEST_ID to requestId,
                Protocol.KEY_ART_TOKEN to token,
                Protocol.KEY_ART_TOTAL_BYTES to payload.totalBytes.toLong(),
                Protocol.KEY_ART_OFFSET to offset.toLong(),
                Protocol.KEY_ART_WIDTH to payload.width,
                Protocol.KEY_ART_HEIGHT to payload.height,
                Protocol.KEY_ART_FORMAT to payload.format,
                Protocol.KEY_ART_DATA to payload.bytes.copyOfRange(offset, end),
            )
            offset = end
        }
        return chunks
    }
}
