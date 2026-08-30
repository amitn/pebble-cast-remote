package com.example.pebblecast

import android.util.Log
import com.example.pebblecast.protocol.ArtCodec
import com.example.pebblecast.protocol.ArtPayload
import com.example.pebblecast.protocol.ArtRequest
import com.example.pebblecast.protocol.ArtResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Runs one `CMD_GET_ART` to completion: fetch, encode, chunk, send (protocol.md §12).
 *
 * ## Where the decisions are
 * Nowhere here. `CommandRouter` decided this is a well-formed art request and handed over an
 * [ArtRequest] with the edge already clamped and the format already validated; `ArtCodec`
 * decides the rendered size, the quantisation, the packing and the chunk boundaries;
 * `ArtFetcher` does the network. What is left — and it is all this class is — is ordering:
 * check the token is still current, get the pixels, hand them to the encoder, and put the
 * chunks on the wire one at a time.
 *
 * ## Off the caller's thread, always
 * [start] returns immediately. `PebbleListenerService.onMessageReceived` must acknowledge the
 * watch's message promptly, and a transfer is a network fetch plus a dozen Bluetooth sends; a
 * Cast callback or a bound-service callback must never wait on either. The work runs on the
 * scope the owning service passes in, so it dies with that service instead of outliving it.
 *
 * ## One at a time, and abandoned the moment it is stale
 * A new request cancels the one in flight, and every chunk is preceded by a re-read of the
 * current art token. protocol.md §12.3 makes a stale chunk harmless — the watch drops anything
 * whose `ART_TOKEN` is not what it is assembling — but harmless is not free: finishing a run of
 * chunks for a track that has already changed spends the radio on bytes that will be discarded
 * and delays the image the watch actually wants.
 *
 * ## Failure is silence
 * Artwork is decorative (§12.3): "a failed transfer is never an error the user sees — it just
 * leaves the artwork blank". No path here sends an `ERROR`, and no path throws into the
 * service. A failed fetch, an undecodable image, a payload over budget: all of them end as a
 * log line and no chunks.
 */
class ArtTransfer(
    private val controller: CastController,
    private val publisher: StatusPublisher,
    private val scope: CoroutineScope,
    private val fetcher: ArtFetcher = ArtFetcher(),
) {

    private var job: Job? = null

    /**
     * Begin serving [request], cancelling any transfer already running.
     *
     * Synchronized rather than suspending so it can be called straight from a message callback:
     * the only shared state is [job], and the swap has to be atomic or two transfers could end
     * up interleaving chunks on one link.
     */
    @Synchronized
    fun start(request: ArtRequest, watch: WatchIdentifier?) {
        // The previous transfer is for an older token (or a retry of this one). Either way its
        // remaining chunks are wasted radio time now.
        job?.cancel()
        job = scope.launch {
            try {
                run(request, watch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                // Never let a decorative feature take down a bound service. Type name only:
                // an exception message can quote the artwork URL back (§13).
                Log.w(TAG, "Art transfer failed: ${t::class.java.simpleName}")
            }
        }
    }

    /** Stop any transfer in flight and drop the cached image. Called when the owner goes away. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        fetcher.clear()
    }

    // ------------------------------------------------------------------ the transfer

    private suspend fun run(request: ArtRequest, watch: WatchIdentifier?) {
        // §12.1: `0` means "no artwork", so there is nothing to serve and nothing to say.
        if (request.token == 0L) return

        // The watch asks for the token the last STATUS gave it. If the media has moved on since,
        // sending the *new* image under the *old* token would be dropped by the watch, and
        // sending it under the new token would answer a question nobody asked. The reply that
        // just went out already carries the new token, so the watch will ask again.
        if (currentArtToken() != request.token) {
            Log.i(TAG, "Art request is for a token that is no longer current; ignoring")
            return
        }

        val url = withContext(Dispatchers.Main.immediate) {
            runCatching { controller.artworkUrl() }.getOrNull()
        } ?: return

        // Network + decode. Cached by token, so the two retries §12.3 allows never go out again.
        val bitmap = fetcher.fetch(request.token, url) ?: return

        coroutineContext.ensureActive()

        // OFF THE MAIN THREAD, explicitly. `BasePebbleListenerService.coroutineScope` is a
        // `MainScope()` — javap on io.rebble.pebblekit2:client:1.3.0 shows the constructor
        // assigning `CoroutineScopeKt.MainScope()` — so everything launched on it starts on
        // Dispatchers.Main. Copying the pixels out and box-averaging a 256x256 source down to
        // 64x64 is tens of thousands of arithmetic operations; on the main thread that is a
        // dropped frame or several, for a decorative image.
        val chunks = withContext(Dispatchers.Default) {
            val source = BitmapArtSource.of(bitmap) ?: return@withContext null

            // Every protocol decision about the pixels lives in here: scale to the requested
            // edge preserving aspect, quantise, pack per §12.2, and refuse rather than truncate.
            val payload = when (val encoded = ArtCodec.encode(source, request.maxEdge, request.format)) {
                is ArtResult.Ok -> encoded.payload
                is ArtResult.Failure -> {
                    // Deliberately not sent to the watch. §12.3: a failed transfer is never a
                    // user-visible error, so the error code goes to logcat and the watch simply
                    // renders no artwork. (With the edge clamped to ART_MAX_EDGE and
                    // ART_MAX_BYTES equal to ART_MAX_EDGE squared, ERROR_ART_TOO_LARGE is
                    // unreachable from here — it is checked because that relationship is
                    // ArtCodec's to guarantee, not this class's to assume.)
                    Log.w(TAG, "Art encode refused: code ${encoded.errorCode}")
                    return@withContext null
                }
            }

            ArtCodec.chunk(
                payload = payload,
                token = request.token,
                requestId = request.requestId,
                maxDataBytes = dataBudget(payload.totalBytes, request),
            )
        } ?: return

        // §12.1 step 4: ascending offset order, one in flight at a time. `send` suspends until
        // PebbleKit has a per-watch outcome, so awaiting it *is* the flow control — firing all
        // of them at once would queue a dozen AppMessages on a link sized for one.
        for (chunk in chunks) {
            coroutineContext.ensureActive()
            // Re-checked per chunk, not once at the top: a track can change in the seconds a
            // transfer takes, and the rest of this run is then pure waste (§12.3).
            if (currentArtToken() != request.token) {
                Log.i(TAG, "Artwork changed mid-transfer; abandoning the remaining chunks")
                return
            }
            publisher.send(watch, chunk)
        }
    }

    /**
     * The `ART_DATA` budget for one chunk, measured rather than assumed.
     *
     * protocol.md §12.3 says "the phone must not assume a fixed inbox", and it also cannot
     * assume a fixed *overhead*: an `ART_CHUNK` carries nine other keys, and what they cost on
     * the wire is a property of PebbleKit's dictionary encoding, not of this file. So the
     * overhead is obtained by encoding a real chunk of this exact payload with a single data
     * byte and asking [StatusPublisher.encodedSize] how big it came out; subtracting that one
     * byte leaves everything the data has to share the message with.
     *
     * [INBOX_BYTES] and [FRAMING_HEADROOM_BYTES] are the remaining unknowns — see their comments.
     */
    private fun dataBudget(totalBytes: Int, request: ArtRequest): Int {
        val fallback = FALLBACK_DATA_BYTES.coerceAtMost(totalBytes.coerceAtLeast(1))

        // A one-byte-payload chunk has exactly the keys and value widths a real one has; only
        // ART_DATA's length differs, and that is the byte being subtracted.
        val probe = ArtCodec.chunk(
            payload = ArtPayload(
                bytes = ByteArray(1),
                width = 1,
                height = 1,
                format = request.format,
            ),
            token = request.token,
            requestId = request.requestId,
            maxDataBytes = 1,
        ).firstOrNull() ?: return fallback

        val probeSize = publisher.encodedSize(probe)
        if (probeSize <= 0) return fallback

        val overhead = probeSize - 1
        val budget = INBOX_BYTES - FRAMING_HEADROOM_BYTES - overhead
        if (budget < 1) {
            // The envelope alone does not fit. Nothing useful can be sent; a 1-byte chunk would
            // just be a slower way to overflow the same inbox.
            Log.w(TAG, "ART_CHUNK envelope exceeds the message budget")
            return fallback
        }
        return budget
    }

    /**
     * The art token as it is *right now*, read on the main thread because that is where the
     * Cast SDK wants to be read. Returns 0 on any failure, which aborts the transfer — the
     * correct direction to fail in for something decorative.
     */
    private suspend fun currentArtToken(): Long = withContext(Dispatchers.Main.immediate) {
        runCatching { controller.artToken() }.getOrDefault(0L)
    }

    private companion object {
        const val TAG = "ArtTransfer"

        /**
         * VERIFY: the watch's AppMessage inbox size, in bytes.
         *
         * protocol.md §12.3 tells the *watch* to open its inbox at
         * `app_message_inbox_size_maximum()` and adapt, and tells the phone not to assume a
         * fixed inbox — but PebbleKit Android 2 1.3.0 exposes no negotiated size to assume or
         * not assume. `PebbleSender` (javap: `sendDataToPebble`, `startAppOnTheWatch`,
         * `stopAppOnTheWatch`, `insertTimelinePin`, `deleteTimelinePin`) has no size accessor,
         * `PebbleInfoRetriever` reports only watch id, name, platform, revision and firmware
         * version, and protocol.md defines no key for the watch to report its inbox. So this
         * number cannot be negotiated from here; it is the floor the phone can rely on.
         *
         * 512 is that floor: it is what `watch/src/c/main.c` passes to `app_message_open`
         * today, and §12.3 has the watch moving to the firmware *maximum*, which is never
         * smaller. Sizing to it is therefore safe both before and after that change — at the
         * cost of more chunks than a large inbox would need (a full 64×64 8-bit image is
         * 4096 bytes, so roughly ten messages rather than one).
         *
         * If a later PebbleKit exposes the real budget, or protocol.md gains a key for the
         * watch to report it, replace this with that value; the arithmetic around it already
         * measures the envelope exactly and needs no other change.
         */
        const val INBOX_BYTES = 512

        /**
         * VERIFY: bytes of [INBOX_BYTES] left unused, for whatever the firmware puts around a
         * dictionary inside the inbox buffer.
         *
         * `sizeInBytes()` measures the *dictionary* — the tuple count plus each entry's key,
         * type, length and value — and `app_message_open`'s argument sizes the whole receive
         * buffer, which is the dictionary plus framing the SDK does not document a formula for.
         * Overshooting is not a graceful degradation: the watch's inbox-dropped handler fires
         * and every chunk of every image is lost, which looks exactly like a broken transfer
         * rather than like a size problem. One extra chunk per image is a cheap premium against
         * that, and the honest alternative — deriving the exact framing overhead — needs the
         * firmware source, not javap.
         */
        const val FRAMING_HEADROOM_BYTES = 64

        /**
         * Used only if the envelope cannot be measured at all — [StatusPublisher.encodedSize]
         * refusing to encode a chunk would mean this module and the protocol module disagree
         * about a key, which is a bug, not a runtime condition. Deliberately small: the point
         * is to stay inside any plausible inbox, not to be fast.
         */
        const val FALLBACK_DATA_BYTES = 64
    }
}
