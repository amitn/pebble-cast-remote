package com.example.pebblecast

import android.content.Context
import android.util.Log
import com.example.pebblecast.protocol.Protocol
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import io.rebble.pebblekit2.common.util.sizeInBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sends an already-built phone -> watch field map to the watch (README_ARCH.md §9).
 *
 * This class contains no policy. `CommandRouter` decides *what* the fields are; this turns
 * `Map<Int, Any>` into PebbleKit dictionary items and puts them on the wire. The only
 * knowledge it carries is the key -> wire-type table from protocol.md §1, which cannot live
 * in the protocol module because that module must not depend on PebbleKit.
 *
 * ## API notes (checked against io.rebble.pebblekit2:client:1.3.0 with javap)
 * * `DefaultPebbleSender(context: Context)` takes a Context, hence [context].
 * * `PebbleSender : AutoCloseable`, so `use {}` is the right shape and the sender is closed
 *   on every path.
 * * `sendDataToPebble(uuid, data, watches = …)` returns
 *   `Map<WatchIdentifier, TransmissionResult>` — a per-watch outcome that is logged, because
 *   "the call returned" is not "the watch got it".
 *
 * @param scope a service- or lifecycle-owned scope. Never `GlobalScope`: when the service
 *   dies a queued send must die with it, or a stale STATUS lands on the watch after the
 *   world moved on.
 */
class StatusPublisher(
    private val context: Context,
    private val scope: CoroutineScope
) {

    // Send serialization lives in the companion (see SEND_LOCK): it must span every
    // StatusPublisher in the process, not just this instance.

    /** Fire-and-forget send on the owning scope. Used from Cast callbacks and onAppOpened. */
    fun sendAsync(watch: WatchIdentifier?, fields: Map<Int, Any>) {
        scope.launch { send(watch, fields) }
    }

    /**
     * Sends one field map. Never throws: a failed publish must not take down the listener
     * service, and the watch has its own "Phone unavailable" state for a dropped reply.
     *
     * Safe to call from any dispatcher — it moves itself off the caller's thread, so a
     * caller that had to read the Cast state on the main thread does not block it on I/O.
     *
     * @param watch the watch to answer. When null (nothing has identified itself yet) the
     *   send falls back to the library's default target set.
     */
    suspend fun send(watch: WatchIdentifier?, fields: Map<Int, Any>) = withContext(Dispatchers.IO) {
        val payload = try {
            toDictionary(fields)
        } catch (t: Throwable) {
            // Encoding failed, which means the router and this table disagree about a key.
            // Log the shape, never the values (protocol.md payloads can carry a media title;
            // README_ARCH.md §13 forbids logging content and URLs).
            Log.e(TAG, "Refusing to send malformed payload: ${t.message}")
            return@withContext
        }

        SEND_LOCK.withLock {
            try {
                DefaultPebbleSender(context).use { sender ->
                    // Target the watch that actually talked to us. Broadcasting to every
                    // paired watch would answer a command on a watch that never sent one.
                    val results = if (watch != null) {
                        sender.sendDataToPebble(Protocol.APP_UUID, payload, listOf(watch))
                    } else {
                        sender.sendDataToPebble(Protocol.APP_UUID, payload)
                    }
                    logOutcomes(results)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Send to watch failed: ${t::class.java.simpleName}")
            }
        }
    }

    /**
     * How many bytes [fields] occupies once encoded as a Pebble dictionary, or -1 if it cannot
     * be encoded at all.
     *
     * This is what lets [ArtTransfer] size an `ART_CHUNK` against the real wire format instead
     * of estimating it (protocol.md §12.3: the phone must not assume). PebbleKit's own
     * `Map<UInt, PebbleDictionaryItem>.sizeInBytes()` is the measurement — javap against
     * `io.rebble.pebblekit2:common:1.3.0` shows it as `1 + Σ(PEBBLE_DICTIONARY_TUPLE_HEADER_SIZE
     * + item.size)`, with that constant declared as `7`, which is the one-byte tuple count plus
     * the 4-byte key, 1-byte type and 2-byte length of every entry. Computing the same sum by
     * hand here would be a second copy of a number the library already owns.
     */
    fun encodedSize(fields: Map<Int, Any>): Int =
        runCatching { toDictionary(fields).sizeInBytes() }.getOrDefault(-1)

    /**
     * A queued send is not a delivered one. Anything other than [TransmissionResult.Success]
     * is the single most useful line in the log when the watch "just does not update"
     * (README_ARCH.md §12), so it is recorded per watch — by result type only, never with
     * payload contents.
     */
    private fun logOutcomes(results: Map<WatchIdentifier, TransmissionResult>?) {
        // Nullable: as resolved by the compiler, `sendDataToPebble` hands back a platform
        // type, so a null result map is possible even though the Kotlin signature reads
        // non-null. Treating that as "no per-watch outcome reported" is the honest reading.
        if (results == null) {
            Log.w(TAG, "Send returned no per-watch result")
            return
        }
        for ((watch, result) in results) {
            if (result !is TransmissionResult.Success) {
                // WatchIdentifier is a value class over a String; log a short prefix rather
                // than the full identifier (README_ARCH.md §13: store/log the minimum).
                Log.w(TAG, "Send not delivered to ${watch.value.take(8)}…: $result")
            }
        }
    }

    /**
     * Key -> wire type, straight from protocol.md §1. The router hands over plain
     * Int/Long/String values; the table decides how each one is framed.
     *
     * An unknown key is dropped rather than guessed at: protocol.md §1 reserves key ranges
     * and says a receiver ignores unknown keys, so inventing a framing for one would put
     * bytes on the wire that no revision of the watch app can read.
     *
     * `PebbleDictionaryItem.UInt8`/`UInt32` each have a convenience constructor taking `Int`
     * and `Long` respectively (alongside the `UByte`/`UInt` primaries), which is exactly the
     * shape `StatusCodec.encode` produces.
     */
    private fun toDictionary(fields: Map<Int, Any>): Map<UInt, PebbleDictionaryItem> {
        val out = LinkedHashMap<UInt, PebbleDictionaryItem>(fields.size)
        for ((key, value) in fields) {
            val item: PebbleDictionaryItem = when (key) {
                Protocol.KEY_PROTOCOL_VERSION,
                Protocol.KEY_MESSAGE_TYPE,
                Protocol.KEY_COMMAND,
                Protocol.KEY_CAST_CONNECTED,
                Protocol.KEY_PLAYBACK_STATE,
                Protocol.KEY_VOLUME_PERCENT,
                Protocol.KEY_MUTED,
                Protocol.KEY_ERROR_CODE -> PebbleDictionaryItem.UInt8(asUInt8(key, value))

                // §12: the art dimensions and the format are uint8 like the rest of the row
                // above; the watch clamps its request to ART_MAX_EDGE (64), so neither edge can
                // reach 256.
                Protocol.KEY_ART_WIDTH,
                Protocol.KEY_ART_HEIGHT,
                Protocol.KEY_ART_FORMAT -> PebbleDictionaryItem.UInt8(asUInt8(key, value))

                // §13: the list is capped at DEVICE_LIST_MAX (24), so neither the count nor
                // the index can reach 256 and both are uint8 like the row above.
                Protocol.KEY_DEVICE_COUNT,
                Protocol.KEY_DEVICE_INDEX -> PebbleDictionaryItem.UInt8(asUInt8(key, value))

                Protocol.KEY_REQUEST_ID,
                Protocol.KEY_POSITION_SECONDS,
                Protocol.KEY_DURATION_SECONDS,
                Protocol.KEY_ART_TOKEN,
                Protocol.KEY_ART_TOTAL_BYTES,
                Protocol.KEY_ART_OFFSET -> PebbleDictionaryItem.UInt32(asUInt32(key, value))

                Protocol.KEY_TITLE,
                Protocol.KEY_DEVICE_NAME,
                // §13.2: a *listed* device name, not the current one. Same budget, same
                // wire type, different meaning — see KEY_DEVICE_LIST_NAME.
                Protocol.KEY_DEVICE_LIST_NAME,
                Protocol.KEY_ERROR_TEXT -> PebbleDictionaryItem.Text(asText(key, value))

                // The only binary key in the protocol (§1 key 24). `PebbleDictionaryItem.Bytes`
                // takes a ByteArray and reports its own encoded size, both confirmed with javap
                // against io.rebble.pebblekit2:common:1.3.0.
                Protocol.KEY_ART_DATA -> PebbleDictionaryItem.Bytes(asBytes(key, value))

                // KEY_ARGUMENT is watch -> phone only and never appears in a reply.
                //
                // NOTE: this table has to grow with protocol.md §1. A key the router emits but
                // this `when` does not name is dropped here with only a warning in the log, so
                // the far side sees a message that is well formed and missing the very field
                // the feature needs. That is exactly how §13 first failed on hardware: the
                // watch sat on "Scanning..." while this logged "Dropping unknown outbound key
                // 28" forty times.
                else -> {
                    Log.w(TAG, "Dropping unknown outbound key $key")
                    continue
                }
            }
            // The wire dictionary is keyed by UInt; the protocol module keys by Int.
            out[key.toUInt()] = item
        }
        return out
    }

    private fun asUInt8(key: Int, value: Any): Int =
        asLong(key, value).coerceIn(0L, 255L).toInt()

    private fun asUInt32(key: Int, value: Any): Long =
        asLong(key, value).coerceIn(0L, MAX_UINT32)

    private fun asText(key: Int, value: Any): String = when (value) {
        is String -> value
        else -> throw IllegalArgumentException("key $key: expected String, got ${typeOf(value)}")
    }

    private fun asBytes(key: Int, value: Any): ByteArray = when (value) {
        is ByteArray -> value
        else -> throw IllegalArgumentException("key $key: expected ByteArray, got ${typeOf(value)}")
    }

    /**
     * StatusCodec already clamped and truncated (protocol.md §8); the clamping above is a
     * second belt on the boundary where a Long becomes an unsigned wire value, because a
     * silent wraparound here would show the watch a plausible wrong number rather than an
     * obvious wrong one.
     */
    private fun asLong(key: Int, value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Boolean -> if (value) 1L else 0L   // defensive: the codec is expected to emit 0/1
        else -> throw IllegalArgumentException("key $key: expected number, got ${typeOf(value)}")
    }

    /** Type name only — never the value, which may be a media title. */
    private fun typeOf(value: Any): String = value::class.java.simpleName

    private companion object {
        const val TAG = "StatusPublisher"
        const val MAX_UINT32 = 4_294_967_295L

        /**
         * Process-wide, because there are two publishers: one owned by
         * [PebbleListenerService] answering watch commands and one owned by [StatusPushService]
         * pushing Cast events. They share a single AppMessage link, so two overlapping sends
         * could interleave dictionaries and let an older snapshot land after a newer one.
         */
        val SEND_LOCK = Mutex()
    }
}
