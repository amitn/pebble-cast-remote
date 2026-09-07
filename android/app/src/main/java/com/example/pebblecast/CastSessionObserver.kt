package com.example.pebblecast

import android.content.Context
import android.util.Log
import com.example.pebblecast.protocol.PlaybackState
import com.example.pebblecast.protocol.Protocol
import com.example.pebblecast.protocol.StatusCodec
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Watches the Cast world and publishes STATUS snapshots to the watch when it changes
 * (README_ARCH.md §7 and §9).
 *
 * Owned by [StatusPushService], and by nothing else: [start] when that service enters the
 * foreground, [stop] in its `onDestroy`. Registration is strictly paired, because a
 * `SessionManagerListener` that outlives its owner keeps publishing to a watch that is no longer
 * listening.
 *
 * It used to be owned by [MainActivity] (`onStart`/`onStop`), which meant every push stopped the
 * moment the user put the phone away — the gap the service exists to close (README_ARCH.md §9).
 * Do not re-add a second owner: two observers would register two `SessionManagerListener`s and
 * two `RemoteMediaClient.Callback`s, and every Cast event would go out twice.
 *
 * ## Why the media callback reference is held, when nothing else is
 * [CastController] deliberately never caches a client (README_ARCH.md §12). This class must,
 * for exactly one reason: a `RemoteMediaClient.Callback` can only be unregistered from the
 * *same* client instance it was registered on. [registeredClient] is that handle and is used
 * for nothing else — never to issue a command. When the session changes, the old callback is
 * removed from the old client before a new one is added, so a callback from a dead session
 * cannot overwrite current status (README_ARCH.md §15).
 *
 * ## Rate limiting (README_ARCH.md §9)
 * Cast fires status updates in bursts — a volume nudge, a buffering blip, and a metadata
 * update can all land within a few milliseconds. Publishing each one would flood a Bluetooth
 * link whose whole message budget is a few hundred bytes. Every trigger therefore goes
 * through a CONFLATED channel: a burst collapses to one publish, that publish waits
 * [DEBOUNCE_MS] so the burst can finish first, and [MIN_INTERVAL_MS] after it nothing else
 * can go out. The watch loses no information because a STATUS is a complete snapshot
 * (protocol.md §6.4) — the last one always wins.
 */
class CastSessionObserver(
    private val context: Context,
    private val controller: CastController,
    private val publisher: StatusPublisher,
    private val scope: CoroutineScope
) {

    @Suppress("DEPRECATION")   // see the note in CastController
    private val castContext: CastContext by lazy { CastContext.getSharedInstance(context) }

    /** See the class doc: held ONLY so the callback can be removed from the right client. */
    private var registeredClient: RemoteMediaClient? = null

    /** Conflated: an overflowing burst of triggers collapses into one pending publish. */
    private val publishRequests = Channel<Unit>(Channel.CONFLATED)

    private var pumpJob: Job? = null
    private var positionJob: Job? = null

    /**
     * Status changes on a device joined through [DeviceLink] (protocol.md §13).
     *
     * A joined device produces no `SessionManager` events at all — this app owns no session on
     * it — so without this the watch would render whatever it saw at connect time and then go
     * silent while the volume moved and tracks changed under it. Routed into the same
     * [requestPublish] as everything else, so the coalescing and rate limiting of §9 apply
     * equally and a chatty receiver cannot flood the Bluetooth link.
     */
    private val deviceLinkListener: () -> Unit = { requestPublish() }

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        castContext.sessionManager.addSessionManagerListener(
            sessionListener,
            CastSession::class.java
        )
        // Rejoin case: a session may already exist from before this Activity started.
        attachMediaCallback(castContext.sessionManager.currentCastSession?.remoteMediaClient)

        DeviceLink.addListener(deviceLinkListener)

        pumpJob = scope.launch { pump() }
        positionJob = scope.launch { positionTicker() }

        requestPublish()
    }

    fun stop() {
        castContext.sessionManager.removeSessionManagerListener(
            sessionListener,
            CastSession::class.java
        )
        DeviceLink.removeListener(deviceLinkListener)
        detachMediaCallback()
        positionJob?.cancel(); positionJob = null
        pumpJob?.cancel(); pumpJob = null
    }

    // ---------------------------------------------------------------- session events

    /**
     * `SessionManagerListener<T : Session>` has exactly these nine methods in 21.2.0
     * (checked with javap). A version that adds or renames one turns this into a compile
     * error — the loud, fixable kind.
     */
    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            attachMediaCallback(session.remoteMediaClient)
            requestPublish()
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            attachMediaCallback(session.remoteMediaClient)
            requestPublish()
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            detachMediaCallback()
            requestPublish()
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            // The client is about to become invalid; drop the callback but keep the session
            // listener so a resume can re-attach.
            detachMediaCallback()
            requestPublish()
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) =
            publishSessionError(error)

        override fun onSessionResumeFailed(session: CastSession, error: Int) =
            publishSessionError(error)

        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
    }

    /**
     * `RemoteMediaClient.Callback` is an abstract class with empty default bodies (javap,
     * 21.2.0), so overriding this subset is fine. `onMediaError(MediaError)` and
     * `onAdBreakStatusUpdated()` also exist and are deliberately not taken: a media error
     * already arrives as a status update, and ad breaks are out of scope for the MVP.
     */
    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = requestPublish()
        override fun onMetadataUpdated() = requestPublish()
        override fun onQueueStatusUpdated() = requestPublish()
        override fun onPreloadStatusUpdated() = requestPublish()
    }

    private fun attachMediaCallback(client: RemoteMediaClient?) {
        if (client === registeredClient) return
        detachMediaCallback()
        if (client == null) return
        client.registerCallback(mediaCallback)
        registeredClient = client
    }

    private fun detachMediaCallback() {
        registeredClient?.let { old ->
            runCatching { old.unregisterCallback(mediaCallback) }
                .onFailure { Log.w(TAG, "unregisterCallback failed on a stale client") }
        }
        registeredClient = null
    }

    // ---------------------------------------------------------------- publishing

    /** Ask for a publish. Cheap, non-blocking, and safe to call from a burst of callbacks. */
    fun requestPublish() {
        publishRequests.trySend(Unit)
    }

    private suspend fun pump() {
        for (unused in publishRequests) {
            delay(DEBOUNCE_MS)      // let the rest of the burst arrive and be conflated away
            publishNow()
            delay(MIN_INTERVAL_MS)  // floor on the outbound rate
        }
    }

    /**
     * Reads the snapshot and hands it to the publisher.
     *
     * Runs on the scope's dispatcher, which [StatusPushService] supplies as a main-thread
     * scope — required, because reading the Cast session is a main-thread call.
     * Sending is the publisher's problem and happens off the main thread.
     */
    private fun publishNow() {
        val watch = WatchLink.watch ?: return   // nobody has ever talked to us; nothing to say
        publisher.sendAsync(watch, StatusCodec.encode(controller.snapshot(), requestId = 0L))
    }

    /**
     * A session failed to start or resume. protocol.md §2: an ERROR is always followed by a
     * fresh STATUS, so the watch never sits on an error screen with no way back — hence the
     * [requestPublish] at the end.
     *
     * `encodeError` alone returns only the five error/envelope keys, so it is overlaid on a
     * complete snapshot exactly as `CommandRouter.errorReply` does. Without that, the watch
     * would receive a partial message and protocol.md §6.4 (a STATUS is a complete snapshot,
     * never a partial update) would be broken from this side.
     */
    private fun publishSessionError(castStatusCode: Int) {
        Log.w(TAG, "Cast session error, status code $castStatusCode")
        val watch = WatchLink.watch ?: return
        val fields = StatusCodec.encode(controller.snapshot(), requestId = 0L) +
            StatusCodec.encodeError(
                errorCode = Protocol.ERROR_NO_SESSION,
                // Kept short and human: protocol.md §1 caps ERROR_TEXT at 48 bytes and
                // StatusCodec truncates. A raw Cast status code would mean nothing on a
                // watch face, so it goes to logcat instead.
                errorText = "Cast connect failed",
                requestId = 0L
            )
        publisher.sendAsync(watch, fields)
        requestPublish()
    }

    /**
     * Position ticker. protocol.md carries position in whole seconds and README_ARCH.md §9
     * says to send it every 5-10 s while playing and let the watch extrapolate the seconds
     * in between, rather than streaming it.
     *
     * Two gates: only while the watch app is open, and only while something is actually
     * playing. A paused or idle session produces no traffic at all.
     */
    private suspend fun positionTicker() {
        while (scope.isActive) {
            delay(POSITION_INTERVAL_MS)
            if (!WatchLink.appOpen) continue
            if (controller.snapshot().playbackState != PlaybackState.PLAYING) continue
            requestPublish()
        }
    }

    private companion object {
        const val TAG = "CastSessionObserver"

        /** Collect a burst before publishing (README_ARCH.md §9: 100-200 ms). */
        const val DEBOUNCE_MS = 150L

        /** Floor between publishes: "at most a few updates per second". */
        const val MIN_INTERVAL_MS = 250L

        /** Periodic position refresh while playing (README_ARCH.md §9: 5-10 s). */
        const val POSITION_INTERVAL_MS = 7_000L
    }
}
