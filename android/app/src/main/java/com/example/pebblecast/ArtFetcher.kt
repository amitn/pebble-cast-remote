package com.example.pebblecast

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

/**
 * Downloads and decodes one piece of Cast artwork, off the main thread (protocol.md §12).
 *
 * ## This is I/O, not policy
 * Nothing here knows about `ART_FORMAT`, chunking, `GColor8`, or `ART_MAX_BYTES`. It turns a
 * URL into a [Bitmap] (or into nothing) and remembers the last one. Every decision about how
 * that bitmap becomes bytes on the wire belongs to `ArtCodec` in the pure-JVM protocol module,
 * where it is unit-tested.
 *
 * ## The URL is untrusted
 * An artwork URL comes out of `MediaMetadata`, which comes from whatever loaded the media —
 * in the general case an attacker-influenced string, not something this app authored. So:
 *
 *  * **HTTPS only.** [fetch] refuses anything else outright, including a plaintext `http://`
 *    URL, before a socket is opened. `HttpURLConnection` also refuses to follow a cross-protocol
 *    redirect, so an `https` → `http` downgrade fails rather than silently going in the clear.
 *  * **Bounded in time** ([CONNECT_TIMEOUT_MS] / [READ_TIMEOUT_MS] per socket operation and
 *    [TOTAL_TIMEOUT_MS] over the whole fetch), so a server that accepts a connection and then
 *    dribbles bytes cannot pin a coroutine open indefinitely.
 *  * **Bounded in size** ([MAX_DOWNLOAD_BYTES]). The declared `Content-Length` is checked when
 *    present, and the read loop enforces the cap regardless, because a `Content-Length` is a
 *    claim rather than a fact.
 *  * **Never logged.** README_ARCH.md §13 forbids putting signed media URLs in logs; the same
 *    reasoning applies to an artwork URL, which can carry a token in its query string. Failures
 *    are logged by *reason*, never with the URL, the host, or the bytes.
 *
 * Every failure is silent to the user (protocol.md §12.3: artwork is decorative). [fetch]
 * returns `null` and the caller sends no chunks; the watch renders a blank image, which every
 * state is required to do anyway.
 *
 * ## Caching
 * The last successfully decoded bitmap is kept, keyed by its art token. protocol.md §12.3 lets
 * the watch retry `CMD_GET_ART` twice per token; a retry must be answered from memory rather
 * than by going back to the network. Exactly one entry is held — the current artwork is the
 * only one anybody can ask for, and a bigger cache is just retained memory in a process that
 * also holds a Cast session.
 */
class ArtFetcher {

    /** Serialises fetches so two overlapping requests for one token download it once. */
    private val gate = Mutex()

    @Volatile
    private var cachedToken: Long = 0L

    @Volatile
    private var cached: Bitmap? = null

    /**
     * The artwork for [token], from cache or from the network. `null` on every failure.
     *
     * @param token the non-zero art token the URL belongs to (`CastSnapshot.artToken`).
     * @param url the artwork URL. Not logged, not stored, and rejected unless it is HTTPS.
     */
    suspend fun fetch(token: Long, url: String): Bitmap? {
        if (token == 0L) return null

        // Fast path outside the lock: a retry for the image we already hold must not queue
        // behind an unrelated download.
        cached?.let { if (cachedToken == token && !it.isRecycled) return it }

        return gate.withLock {
            // Re-check: another request may have filled the cache while this one waited.
            cached?.let { if (cachedToken == token && !it.isRecycled) return@withLock it }

            val bitmap = download(url)
            if (bitmap != null) {
                cached = bitmap
                cachedToken = token
            }
            bitmap
        }
    }

    /** Drops the cached bitmap. Called when the owning service goes away. */
    fun clear() {
        cached = null
        cachedToken = 0L
    }

    // ------------------------------------------------------------------ network

    private suspend fun download(url: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            withTimeout(TOTAL_TIMEOUT_MS) {
                val parsed = URL(url)
                // Fail closed, before a socket exists. `equals` on the scheme rather than a
                // `startsWith` on the string: "https-evil://" would pass the latter.
                if (!parsed.protocol.equals("https", ignoreCase = true)) {
                    Log.w(TAG, "Refusing non-HTTPS artwork URL")
                    return@withTimeout null
                }
                val bytes = readBody(parsed) ?: return@withTimeout null
                decode(bytes)
            }
        } catch (timeout: TimeoutCancellationException) {
            // Deliberately caught: this timeout is a normal outcome for a decorative fetch, not
            // a cancellation of the caller. A cancellation of the *transfer* is a different
            // CancellationException and is rethrown by ensureActive() inside the read loop.
            Log.w(TAG, "Artwork fetch timed out")
            null
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            // Type name only. A message can quote the URL back (UnknownHostException does).
            Log.w(TAG, "Artwork fetch failed: ${t::class.java.simpleName}")
            null
        }
    }

    /** @return the response body, or null if anything about it is unacceptable. */
    private suspend fun readBody(url: URL): ByteArray? {
        // openConnection() on an https URL yields an HttpsURLConnection; the check is a belt on
        // the protocol test above, because a custom URLStreamHandler could disagree.
        val connection = url.openConnection() as? HttpsURLConnection ?: return null
        return try {
            connection.apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                // Cross-protocol redirects are never followed by HttpURLConnection, so leaving
                // this on cannot downgrade to plaintext. Same-protocol redirects are ordinary
                // for a CDN-hosted image.
                instanceFollowRedirects = true
                doInput = true
                useCaches = false
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Artwork fetch: HTTP ${connection.responseCode}")
                return null
            }
            // A declared length over the cap is refused before a single byte is buffered. It is
            // only a claim, which is why the read loop enforces the cap as well.
            val declared = connection.contentLengthLong
            if (declared > MAX_DOWNLOAD_BYTES) {
                Log.w(TAG, "Artwork fetch: declared length exceeds the cap")
                return null
            }
            connection.inputStream.use { readCapped(it) }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /**
     * Reads at most [MAX_DOWNLOAD_BYTES], returning null the moment the stream goes over.
     * Truncating instead would hand a corrupt image to the decoder.
     */
    private suspend fun readCapped(input: InputStream): ByteArray? {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        val out = ByteArrayOutputStream(INITIAL_BUFFER_BYTES)
        while (true) {
            // A cancelled transfer (the token moved on) stops pulling bytes immediately.
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_DOWNLOAD_BYTES) {
                Log.w(TAG, "Artwork fetch: body exceeds the cap")
                return null
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ decoding

    /**
     * Decodes with a bounded allocation.
     *
     * The first pass reads the header only (`inJustDecodeBounds`) so a declared 8000×8000 image
     * is rejected without ever allocating its pixels — the size cap above bounds the *encoded*
     * bytes, and a highly compressible PNG can be small on the wire and enormous in memory.
     * The second pass subsamples down towards [DECODE_TARGET_EDGE], comfortably above the
     * 64-pixel `ART_MAX_EDGE` so the final scale still has pixels to average.
     */
    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            Log.w(TAG, "Artwork fetch: undecodable image")
            return null
        }
        if (width.toLong() * height.toLong() > MAX_DECODED_PIXELS) {
            Log.w(TAG, "Artwork fetch: image dimensions exceed the cap")
            return null
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(width, height)
            // 8888 rather than a packed format: ArtCodec quantises the channels itself, and
            // giving it pre-quantised RGB_565 input would quantise twice.
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** Largest power of two that keeps the longest edge at or above [DECODE_TARGET_EDGE]. */
    private fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        var edge = maxOf(width, height)
        while (edge / 2 >= DECODE_TARGET_EDGE) {
            edge /= 2
            sample *= 2
        }
        return sample
    }

    private companion object {
        const val TAG = "ArtFetcher"

        /** Per-socket bounds. Short: nobody is waiting on a decorative image. */
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 5_000

        /**
         * Whole-fetch bound, including redirects and decoding. Covers the case the per-socket
         * timeouts do not: a server that keeps the connection alive and trickles bytes.
         */
        const val TOTAL_TIMEOUT_MS = 12_000L

        /** 2 MiB. A 4 KiB payload never needs more; anything larger is not worth the radio. */
        const val MAX_DOWNLOAD_BYTES = 2L * 1024 * 1024

        /** ~16 megapixels: bounds the *decoded* allocation, which the byte cap does not. */
        const val MAX_DECODED_PIXELS = 16L * 1024 * 1024

        const val READ_BUFFER_BYTES = 16 * 1024
        const val INITIAL_BUFFER_BYTES = 64 * 1024

        /**
         * Subsample down to roughly this edge. Well above `ART_MAX_EDGE` (64) so the final
         * smooth scale to the watch's requested size has real pixels to work from.
         */
        const val DECODE_TARGET_EDGE = 256
    }
}
