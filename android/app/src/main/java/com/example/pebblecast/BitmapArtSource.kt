package com.example.pebblecast

import android.graphics.Bitmap
import com.example.pebblecast.protocol.ArtSource

/**
 * Adapts an Android [Bitmap] to the protocol module's [ArtSource] (protocol.md §12).
 *
 * `ArtSource` is deliberately not an Android type, so `ArtCodec` — the scaling, the `GColor8`
 * quantisation, the 1-bit packing, the `ART_MAX_BYTES` refusal — is unit-tested on a bare JDK.
 * This class is the whole of the Android side of that seam, and it makes no decisions: it
 * hands over pixels.
 *
 * The pixels are copied out once, up front, rather than read through `Bitmap.getPixel` on
 * demand. `ArtCodec.encode` box-averages every source pixel that each destination pixel covers,
 * so a 256×256 source is read ~65 000 times for one 64×64 image; that many JNI round trips on a
 * service coroutine is the kind of thing that turns a decorative feature into a jank report.
 * One `IntArray` of the decoded bitmap is at most a megabyte (`ArtFetcher` subsamples to a
 * ~256-pixel edge before this ever sees it) and is released with the transfer.
 */
class BitmapArtSource private constructor(
    override val width: Int,
    override val height: Int,
    private val pixels: IntArray,
) : ArtSource {

    /**
     * `0xAARRGGBB`, exactly the layout `Bitmap.getPixels` produces and [ArtSource] documents.
     * No bounds check: the interface guarantees `0 until width` / `0 until height`.
     */
    override fun argb(x: Int, y: Int): Int = pixels[y * width + x]

    companion object {
        /**
         * @return a source over [bitmap]'s pixels, or null if they cannot be read — a recycled
         *   bitmap, a zero dimension, or a hardware-backed one with no CPU-side pixels. Null is
         *   never an error the user sees: the caller simply sends no chunks (§12.3).
         */
        fun of(bitmap: Bitmap): BitmapArtSource? {
            if (bitmap.isRecycled) return null
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return null

            val pixels = IntArray(width * height)
            // getPixels throws on a HARDWARE-config bitmap (no CPU-accessible pixels).
            // ArtFetcher decodes to ARGB_8888 so that should not arise, but a throw here would
            // otherwise propagate out of a coroutine on a bound service's scope.
            return runCatching {
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                BitmapArtSource(width, height, pixels)
            }.getOrNull()
        }
    }
}
