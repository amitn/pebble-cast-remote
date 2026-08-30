package com.example.pebblecast

import android.util.Log
import com.example.pebblecast.protocol.CommandRouter
import com.example.pebblecast.protocol.Protocol
import com.example.pebblecast.protocol.StatusCodec
import io.rebble.pebblekit2.client.BasePebbleListenerService
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.ReceiveResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * The bound service the Pebble/Core host app delivers watch messages to.
 *
 * **This class is glue and nothing else.** Every decision about what a message means —
 * version checking, deduplication, dispatch, error mapping, and the guarantee that a
 * complete STATUS always comes back — lives in `CommandRouter` in the pure-JVM protocol
 * build (protocol.md §11), where it is tested with a fake `CastCommands`. The three jobs
 * here are:
 *
 *  1. reject anything that is not our watch app (UUID check),
 *  2. reduce the PebbleKit dictionary to the platform-neutral `Map<Int, Any?>` the router
 *     consumes,
 *  3. put the router's reply on the wire.
 *
 * If you find yourself adding an `if` about a command code here, it belongs in the router.
 *
 * ## API notes (io.rebble.pebblekit2:client:1.3.0 — signatures match the official sample)
 * `PebbleDictionary` is a **typealias** for `Map<UInt, PebbleDictionaryItem>`, so a dictionary
 * is keyed by **UInt** while the protocol module keys everything by `Int`. The conversion
 * happens here and in [StatusPublisher], at the edge — nowhere else.
 * `onAppOpened`/`onAppClosed` are not suspending; only `onMessageReceived` is.
 */
class PebbleListenerService : BasePebbleListenerService() {

    private val controller by lazy { CastController(applicationContext) }

    // The base class owns a CoroutineScope (`protected val coroutineScope`) tied to the
    // service, so this module does not create a second one (README_ARCH.md §9: never
    // GlobalScope).
    //
    // VERIFY: javap shows no `onDestroy` override in BasePebbleListenerService 1.3.0, so it
    // is not obvious that it cancels that scope when the service is torn down. It is not
    // this class's place to cancel a scope it does not own; if a leak shows up in testing,
    // raise it upstream rather than cancelling the base's scope from here.
    private val publisher by lazy { StatusPublisher(applicationContext, coroutineScope) }

    /**
     * One router for the life of the service, because the `RequestDeduplicator` inside it is
     * the memory of the last 8 applied request IDs (protocol.md §6.2). Rebuilding it per
     * message would make duplicate suppression a no-op and let a retried CMD_VOLUME_DELTA
     * move the volume twice.
     */
    private val router by lazy { CommandRouter(controller) }

    /**
     * Serves `CMD_GET_ART` (protocol.md §12) on the service's own scope, so a multi-message
     * image transfer never delays the ack for the message that asked for it.
     */
    private val artTransfer by lazy { ArtTransfer(controller, publisher, coroutineScope) }

    override fun onDestroy() {
        // The link is gone, so the push service has nothing left to push to. Stopping it here
        // as well as in onAppClosed covers the path where the host app unbinds without ever
        // telling us the watch app closed.
        StatusPushService.stop(applicationContext)
        // Chunks for a watch that is no longer reachable are pure waste, and the cached bitmap
        // is the largest thing this service holds.
        artTransfer.stop()
        WatchLink.clear()
        super.onDestroy()
    }

    override suspend fun onMessageReceived(
        watchappUUID: UUID,
        data: PebbleDictionary,
        watch: WatchIdentifier
    ): ReceiveResult {
        // Guard 1 of 2 on an exported component (README_ARCH.md §13): only our watch app is
        // answered. Anything else is not our business and gets no state disclosed to it.
        if (watchappUUID != Protocol.APP_UUID) {
            Log.w(TAG, "Ignoring message for foreign watchapp UUID")
            return ReceiveResult.Nack
        }

        WatchLink.remember(watch)

        // Guard 2: the contents are untrusted. Nothing is validated here — the reduction is
        // purely mechanical and `CommandCodec` inside the router answers a missing key, a
        // wrong type, an unknown command or a version mismatch with the right ERROR_* code
        // (protocol.md §6.6). A malformed message is answered, never fatal.
        val fields = reduce(data)

        // `CommandRouter.handleMessage` never throws (protocol.md §11) and always returns a
        // complete STATUS field map (§6.4), so there is no failure path to handle here. It is
        // `handle` plus the one thing the router cannot do itself: a well-formed CMD_GET_ART
        // comes back with an ArtRequest attached (§12.1), because fetching an image needs an
        // HTTP client and the Cast metadata, neither of which belongs in a pure module.
        //
        // Running it on the main thread does two jobs at once: the Cast SDK calls inside
        // CastController want the main thread, and because `handleMessage` is a single
        // non-suspending call it runs to completion within one dispatch. That is what
        // serializes commands (README_ARCH.md §8) and satisfies RequestDeduplicator's
        // "callers serialize" contract (protocol.md §8) without a lock.
        val reply = withContext(Dispatchers.Main.immediate) { router.handleMessage(fields) }

        publisher.send(watch, reply.fields)

        // §12.1 step 4: the STATUS goes first, then the chunks. Started, not awaited — a
        // transfer is a network fetch plus a run of Bluetooth sends, and the host app is
        // waiting on this method for its ack.
        reply.artRequest?.let { artTransfer.start(it, watch) }

        // Acked because the message was received and answered. Whether the Cast receiver
        // liked the command is carried in the STATUS/ERROR fields, not in the transport ack.
        return ReceiveResult.Ack
    }

    /**
     * The watch app was opened. Always send a full snapshot (README_ARCH.md §9) with request
     * ID 0, which protocol.md §7 reserves for "unsolicited".
     *
     * Not a suspending callback in 1.3.0, hence the launch onto the service's scope.
     */
    override fun onAppOpened(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID != Protocol.APP_UUID) return
        WatchLink.remember(watch)
        WatchLink.appOpen = true
        // The watch app is open, so unsolicited Cast pushes are wanted from now until it closes
        // -- including while the phone UI is gone, which is the whole point of the service
        // (README_ARCH.md §9). It owns CastSessionObserver; nothing else in this process does.
        // Internally gated on Play services, so a phone that cannot cast starts nothing.
        StatusPushService.start(applicationContext)
        publishUnsolicitedSnapshot()
    }

    /**
     * The watch app was closed: stop publishing to save both batteries (README_ARCH.md §9).
     * This both clears the flag that gates [CastSessionObserver]'s position ticker and shuts
     * down [StatusPushService], which owns that observer.
     */
    override fun onAppClosed(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID != Protocol.APP_UUID) return
        WatchLink.appOpen = false
        // Stop the foreground service outright rather than merely muting it: an ongoing
        // notification and a registered Cast listener that outlive the watch app are a battery
        // complaint. The next onAppOpened brings both back.
        StatusPushService.stop(applicationContext)
        // Same reasoning for an art transfer: the app that asked for the image is gone, so the
        // rest of its chunks would be discarded on arrival (protocol.md §12.3).
        artTransfer.stop()
    }

    /**
     * Reads the snapshot on the main thread (the Cast SDK requires it) and hands the encoded
     * fields to the publisher, which does the actual I/O off the main thread.
     */
    private fun publishUnsolicitedSnapshot() {
        coroutineScope.launch(Dispatchers.Main.immediate) {
            publisher.sendAsync(
                WatchLink.watch,
                StatusCodec.encode(controller.snapshot(), requestId = 0L)
            )
        }
    }

    /**
     * PebbleKit dictionary -> the platform-neutral map `CommandCodec` decodes
     * (protocol.md §8: "Values arrive as Int/Long/String; anything else is a type error").
     *
     * Unsigned 32-bit widens to `Long` so a large request ID cannot arrive negative.
     * An item this mapping does not understand is stored as `null` rather than dropped: a
     * key that is *present but of the wrong type* must reach the codec so it can answer
     * ERROR_MALFORMED (protocol.md §6.6), whereas dropping it would look like the key was
     * simply absent.
     *
     * `PebbleDictionaryItem.value` is typed per subclass — `UByte` for UInt8, `UInt` for
     * UInt32, and so on — so each branch converts explicitly rather than going through the
     * base class's `Any`.
     */
    private fun reduce(data: PebbleDictionary): Map<Int, Any?> {
        val out = LinkedHashMap<Int, Any?>(data.size)
        for ((key, item) in data) {
            out[key.toInt()] = when (item) {
                is PebbleDictionaryItem.UInt8 -> item.value.toInt()
                is PebbleDictionaryItem.UInt16 -> item.value.toInt()
                is PebbleDictionaryItem.UInt32 -> item.value.toLong()
                is PebbleDictionaryItem.Int8 -> item.value.toInt()
                is PebbleDictionaryItem.Int16 -> item.value.toInt()
                is PebbleDictionaryItem.Int32 -> item.value
                is PebbleDictionaryItem.Text -> item.value
                else -> null   // Bytes, and anything a later release adds: present but
                               // undecodable, which the codec answers as ERROR_MALFORMED.
            }
        }
        return out
    }

    private companion object {
        const val TAG = "PebbleListener"
    }
}

/**
 * The last watch we heard from, and whether its app is open.
 *
 * Process-wide because the Cast callbacks that want to publish live in the Activity
 * ([CastSessionObserver]) while the send path lives in the service, and the manifest gives
 * the service no `android:process`, so both are in the app's main process.
 *
 * Deliberately in-memory only: protocol.md carries no persistent identity, and
 * README_ARCH.md §13 says to store the minimum. It resets when the process does, and the
 * next watch message re-establishes it.
 */
object WatchLink {
    @Volatile
    var watch: WatchIdentifier? = null
        private set

    /** True while the watch app is in the foreground on the watch. */
    @Volatile
    var appOpen: Boolean = false

    fun remember(w: WatchIdentifier) {
        watch = w
    }

    fun clear() {
        watch = null
        appOpen = false
    }
}
