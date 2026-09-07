package com.example.pebblecast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.example.pebblecast.protocol.CastCommands
import com.example.pebblecast.protocol.CastSnapshot
import com.example.pebblecast.protocol.Clamp
import com.example.pebblecast.protocol.PlaybackState
import com.example.pebblecast.protocol.PlayerStateMapper
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlin.math.roundToInt

/**
 * The only class in the app that touches the Google Cast SDK's control surface.
 *
 * It is the app-module half of the seam described in protocol/protocol.md §11: it
 * implements [CastCommands] and nothing else. Every decision — version checking,
 * deduplication, dispatch, error mapping — lives in `CommandRouter` in the pure-JVM
 * protocol build, where it is testable with a fake. There is deliberately no branching here
 * worth testing on a device.
 *
 * ## Never cache a client across sessions
 * README_ARCH.md §12 lists "App controls wrong/old session -> cached client retained after
 * session change" as a named failure mode. Both [session] and [client] below are `get()`
 * properties that re-resolve from `CastContext` on **every single access**. Do not turn
 * either of them into a `val`, a constructor parameter, or a field updated from a session
 * callback.
 *
 * ## Threading
 * The Cast SDK's `SessionManager` / `RemoteMediaClient` want the main thread. Every method
 * here is annotated [MainThread]; `PebbleListenerService` runs `CommandRouter.handle` — and
 * therefore these calls — inside `withContext(Dispatchers.Main.immediate)`, which also
 * serializes commands so two volume changes cannot race (README_ARCH.md §8).
 *
 * ## Asynchrony
 * `play()`, `pause()` and `load()` return a pending Cast result. This controller reports
 * success once the request is *accepted*, which is NOT confirmation that the receiver
 * applied it (README_ARCH.md §7). That is tolerable because the watch never paints an
 * optimistic state (protocol.md §6.3): the truth arrives moments later through
 * `RemoteMediaClient.Callback` -> [CastSessionObserver] -> a fresh STATUS.
 */
class CastController(private val context: Context) : CastCommands {

    // DEPRECATION (real, surfaced by the compiler against 21.2.0): the single-argument
    // `CastContext.getSharedInstance(Context)` is deprecated in favour of
    // `getSharedInstance(Context, Executor)`, which returns a Task instead of throwing when
    // Google Play services is unavailable. Migrating means making Cast initialisation
    // asynchronous everywhere, so it is left as-is for the MVP and tracked in app/README.md.
    @Suppress("DEPRECATION")
    private val castContext: CastContext by lazy { CastContext.getSharedInstance(context) }

    /** The CURRENT session. Re-resolved on every access, on purpose. */
    private val session: CastSession?
        get() = castContext.sessionManager.currentCastSession

    /** The CURRENT session's media client. Re-resolved on every access, on purpose. */
    private val client: RemoteMediaClient?
        get() = session?.remoteMediaClient

    @MainThread
    override fun togglePlayPause(): Result<Unit> = runCatching {
        // A device joined through DeviceLink is driven through the media namespace of
        // whatever application is already running on it, not through a session this app owns
        // (protocol.md §13). Checked first: when both exist, the joined device is the one the
        // user picked on the watch.
        if (joinedDevice) {
            val playing = PlayerStateMapper.fromCastPlayerState(DeviceLink.playerState) ==
                PlaybackState.PLAYING
            (if (playing) DeviceLink.pause() else DeviceLink.play()).getOrThrow()
            return@runCatching
        }
        val media = client ?: error("No controllable Cast media session")
        // `RemoteMediaClient.getPlayerState()` (checked with javap against
        // play-services-cast-framework 21.2.0) returns PLAYER_STATE_IDLE when there is no
        // media status, so it needs no null handling of its own.
        // The PendingResult these return is deliberately not awaited — see the class KDoc.
        // The truth arrives via RemoteMediaClient.Callback and goes out as a fresh STATUS,
        // and the lambda coerces to Unit because the declared return type is Result<Unit>.
        when (media.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING,
            MediaStatus.PLAYER_STATE_BUFFERING -> media.pause()

            MediaStatus.PLAYER_STATE_PAUSED -> media.play()

            else -> error("No playable media")
        }
    }

    @MainThread
    override fun changeVolume(deltaPercent: Int): Result<Unit> = runCatching {
        // Device volume: a receiver-level operation that does not go through the running
        // application, so it works even on a receiver whose media protocol this app cannot
        // read, and it never disturbs what is playing.
        if (joinedDevice) {
            DeviceLink.setVolume((DeviceLink.volume + deltaPercent / 100.0).coerceIn(0.0, 1.0))
                .getOrThrow()
            return@runCatching
        }
        val active = session ?: error("No Cast session")
        // The router already clamped the delta to +/-20 (protocol.md §3); this clamps the
        // resulting absolute level, which is a separate requirement (README_ARCH.md §9).
        //
        // Checked with javap against 21.2.0: `getVolume(): double throws IllegalStateException`
        // and `setVolume(double) throws IOException`, so Kotlin property syntax is right and
        // BOTH throws land inside this runCatching, which is where they belong — a Cast
        // failure becomes ERROR_COMMAND_FAILED on the watch, not a crash in a bound service.
        val current = active.volume.coerceIn(0.0, 1.0)
        active.volume = (current + deltaPercent / 100.0).coerceIn(0.0, 1.0)
    }

    @MainThread
    override fun toggleMute(): Result<Unit> = runCatching {
        if (joinedDevice) {
            DeviceLink.setMute(!DeviceLink.isMute).getOrThrow()
            return@runCatching
        }
        val active = session ?: error("No Cast session")
        // `isMute(): boolean throws IllegalStateException` / `setMute(boolean) throws
        // IOException, IllegalStateException` — again both inside the runCatching.
        active.isMute = !active.isMute
    }

    /**
     * Relative seek — protocol.md §3 and §11.
     *
     * The router clamps the *delta* to +/-300 s and stops there, because only this side can see
     * the duration. The two rules that need it both live here:
     *
     *  * `duration == 0` is live or unknown-length media and cannot be seeked at all. It fails
     *    with a short reason, which `CommandRouter` turns into ERROR_COMMAND_FAILED and puts on
     *    the watch verbatim (StatusCodec truncates to ERROR_TEXT's 48-byte budget), so the text
     *    is written to read on a watch face, not in a log.
     *  * An overshoot **saturates** rather than failing: holding Up near the end of a clip parks
     *    at the end instead of erroring, which is what protocol.md §3 asks for.
     */
    @MainThread
    override fun seek(deltaSeconds: Int): Result<Unit> = runCatching {
        if (joinedDevice) {
            // Same policy as an owned session (§3): saturate into [0, duration] and refuse
            // live or unknown-length media rather than guessing. Clamp.seekTargetMs is the
            // pure-JVM implementation both paths share, so the two cannot drift.
            val targetMs = Clamp.seekTargetMs(
                DeviceLink.positionMs,
                DeviceLink.durationMs,
                deltaSeconds,
            ) ?: error("Live media cannot be seeked")
            DeviceLink.seekTo(targetMs).getOrThrow()
            return@runCatching
        }
        val media = client ?: error("No controllable Cast media session")

        // Same source as snapshot()'s durationSeconds on purpose: the watch clamps its UI against
        // the duration it was told, so seeking must clamp against exactly that number. A live
        // stream reports MediaInfo.UNKNOWN_DURATION (negative), which is why this is `<= 0` and
        // not `== 0`. `RemoteMediaClient.getStreamDuration()` also exists (javap, 21.2.0) but is
        // the *MediaStatus* view and can disagree with the value already sent to the watch.
        val durationMs = media.mediaInfo?.streamDuration ?: 0L

        // The arithmetic - saturate into [0, duration], refuse live media - lives in
        // Clamp.seekTargetMs so it is unit-tested (protocol.md §10). Null means unseekable.
        val targetMs = Clamp.seekTargetMs(media.approximateStreamPosition, durationMs, deltaSeconds)
            ?: error("Live media cannot be seeked")

        // `seek(long)` is DEPRECATED in 21.2.0; `seek(MediaSeekOptions)` is the replacement and
        // is present in the resolved AAR (javap: both overloads plus seek(long, int) and
        // seek(long, int, JSONObject)). RESUME_STATE_UNCHANGED keeps a paused clip paused and a
        // playing one playing — the watch asked to move the position, not to change the
        // transport state.
        //
        // Like play()/pause(), the returned PendingResult is deliberately not awaited: this
        // reports acceptance, and the truth comes back through RemoteMediaClient.Callback ->
        // CastSessionObserver -> a fresh STATUS (see the class KDoc).
        media.seek(
            MediaSeekOptions.Builder()
                .setPosition(targetMs)
                .setResumeState(MediaSeekOptions.RESUME_STATE_UNCHANGED)
                .build()
        )
    }

    /**
     * A complete snapshot of the Cast world, in protocol terms.
     *
     * Never throws: a snapshot has to be producible in every state, because protocol.md
     * §6.4 requires a full STATUS even alongside an error. "No session at all" is a
     * perfectly good snapshot with `connected = false`, and it is what makes the watch show
     * "Select a Cast device on phone" instead of stale metadata.
     *
     * `errorCode`/`errorText` are left at their defaults: this method reports the world, it
     * does not report command outcomes. The router merges the error in.
     */
    @MainThread
    override fun snapshot(): CastSnapshot {
        // A device joined through DeviceLink outranks any session this app owns: it is what the
        // user picked on the watch, and it is the thing the buttons are driving.
        if (DeviceLink.isConnected) {
            return joinedSnapshot()
        }
        val active = session
        val media = active?.remoteMediaClient
        val info = media?.mediaInfo

        // Map through the protocol module rather than importing Cast constants into it:
        // PlayerStateMapper hardcodes the PLAYER_STATE_* integers (protocol.md §8) so the
        // pure-JVM build stays free of the Cast SDK.
        val playback: PlaybackState = if (media == null) {
            // Session but no media client, or no session: IDLE, not UNKNOWN. UNKNOWN means
            // "a Cast state this protocol revision does not model" (protocol.md §4).
            PlaybackState.IDLE
        } else {
            PlayerStateMapper.fromCastPlayerState(media.playerState)
        }

        // `getVolume()` and `isMute()` are both declared `throws IllegalStateException` (javap,
        // 21.2.0) — a session that exists but is not in a connected state throws rather than
        // returning a default. Reading them defensively keeps a *partial* truth (device name,
        // title, playback state) instead of letting one throw collapse the whole snapshot into
        // CommandRouter's UNREADABLE_SNAPSHOT fallback.
        val volume = runCatching { active?.volume ?: 0.0 }.getOrDefault(0.0)
        val muted = runCatching { active?.isMute ?: false }.getOrDefault(false)

        return CastSnapshot(
            connected = active?.isConnected == true,
            deviceName = active?.castDevice?.friendlyName.orEmpty(),
            playbackState = playback,
            // StatusCodec clamps again; clamping here too keeps a rounding surprise out of
            // the encoder's input.
            volumePercent = (volume * 100).roundToInt().coerceIn(0, 100),
            muted = muted,
            // MediaMetadata.KEY_TITLE / getString(String) confirmed with javap.
            // Truncation is StatusCodec's job (protocol.md §8), not this method's — do not
            // take(60) here, it would split a UTF-8 code point.
            title = info?.metadata?.getString(MediaMetadata.KEY_TITLE).orEmpty(),
            positionSeconds = ((media?.approximateStreamPosition ?: 0L) / 1000L)
                .coerceAtLeast(0L),
            // 0 = unknown or live (protocol.md §1). A live stream reports a non-positive or
            // sentinel duration, and dividing it down to 0 is exactly the right answer.
            durationSeconds = ((info?.streamDuration ?: 0L) / 1000L).coerceAtLeast(0L),
            // protocol.md §12.1. Derived from the artwork URL and from nothing else, so it is
            // identical across a pause, a volume nudge and a position tick — see [artToken].
            artToken = artToken()
        )
    }

    /**
     * The snapshot for a device joined rather than owned (protocol.md §13).
     *
     * `playbackState` is IDLE rather than UNKNOWN when there is no media channel: UNKNOWN means
     * "a Cast state this revision does not model" (§4), whereas a receiver running a
     * proprietary protocol is a state we understand perfectly well — we simply cannot read its
     * media. The volume is still live, because volume is a device operation.
     */
    @MainThread
    private fun joinedSnapshot(): CastSnapshot {
        val info = DeviceLink.mediaInfo
        return CastSnapshot(
            connected = true,
            deviceName = DeviceLink.deviceName,
            playbackState = if (DeviceLink.hasMediaChannel) {
                PlayerStateMapper.fromCastPlayerState(DeviceLink.playerState)
            } else {
                PlaybackState.IDLE
            },
            volumePercent = (DeviceLink.volume * 100).roundToInt().coerceIn(0, 100),
            muted = DeviceLink.isMute,
            title = info?.metadata?.getString(MediaMetadata.KEY_TITLE).orEmpty(),
            positionSeconds = (DeviceLink.positionMs / 1000L).coerceAtLeast(0L),
            durationSeconds = (DeviceLink.durationMs / 1000L).coerceAtLeast(0L),
            artToken = artToken(),
        )
    }

    /** True while the watch is driving a device joined through [DeviceLink] rather than a session. */
    private val joinedDevice: Boolean
        @MainThread get() = DeviceLink.isConnected

    // ---------------------------------------------------------------- album art (§12)

    /**
     * The `ART_TOKEN` for the artwork of the current media: a stable non-zero id, or `0` when
     * there is none (protocol.md §12.1).
     *
     * **Stability is the whole contract.** The watch re-fetches an image exactly when this
     * number changes (§12.1 step 2), so a token that wobbled with the playback state or the
     * position would put a fresh multi-message transfer on a Bluetooth link every few seconds.
     * It is therefore a pure function of the artwork URL — the same string that [artworkUrl]
     * would return — and touches no other part of the Cast state. Same image, same token; new
     * image, new token.
     *
     * Never throws: it is read from inside [snapshot], which protocol.md §6.4 requires to be
     * producible in every state.
     */
    // ---- protocol.md §13 device enumeration -------------------------------------------

    private val mediaRouter: MediaRouter by lazy { MediaRouter.getInstance(context) }

    /**
     * The selector the Cast button's own dialog uses.
     *
     * This must be `CastContext.getMergedSelector()` and not a hand-built one. Building it as
     * `categoryForCast(DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)` looks equivalent and is not: that
     * category matches a route only once the provider has resolved *application availability*
     * for that specific receiver ID on that device, which is asynchronous and had not happened
     * for any of them. The observed result was a picker stuck on "Scanning..." while the phone
     * was publishing 29 routes — every one of them rejected by `matchesSelector`.
     *
     * Re-read on each use rather than cached: it throws before `CastContext` is initialised,
     * and the fallback below must not be the answer forever if it is asked too early once.
     */
    private val routeSelector: MediaRouteSelector
        get() {
            val merged = runCatching { castContext.mergedSelector }.getOrNull()
            // An *empty* merged selector is worse than no selector: addCallback with it
            // requests discovery of nothing, so MediaRouter never learns a single route and
            // getRoutes() returns only the phone's own. It comes back empty before CastContext
            // has finished wiring up its session provider, which is exactly when a service
            // handling a watch message is likely to ask.
            return if (merged == null || merged.isEmpty) fallbackSelector else merged
        }

    /** Used only if [routeSelector] is asked before `CastContext` can answer. */
    /**
     * The Default Media Receiver's own category, used when [routeSelector] has nothing better.
     *
     * On its own this is not enough — see [startDiscovery]. A route matches this category only
     * once *application availability* has been resolved for that receiver ID on that device,
     * and that resolution is something an active scan does and a passive discovery request does
     * not.
     */
    private val fallbackSelector: MediaRouteSelector by lazy {
        MediaRouteSelector.Builder()
            .addControlCategory(
                CastMediaControlIntent.categoryForCast(
                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
                )
            )
            .build()
    }

    /**
     * An empty callback whose only job is to exist.
     *
     * `MediaRouter` scans actively only while some callback is registered with
     * `CALLBACK_FLAG_REQUEST_DISCOVERY`; the route list is read from [MediaRouter.getRoutes],
     * not from these methods. Registering is the scan.
     */
    private val discoveryCallback = object : MediaRouter.Callback() {}

    private var discovering = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val stopDiscoveryRunnable = Runnable { stopDiscovery() }

    /**
     * §13.3 rule 5 — discovery is not free, so it runs only while the watch is asking.
     *
     * The watch re-asks about every two seconds while its picker is open, so an idle window a
     * few times that long keeps the scan alive across a walk and shuts it down shortly after
     * the picker closes. Nothing else has to notice the picker closing: the requests simply
     * stop arriving.
     */
    private fun startDiscovery() {
        if (!discovering) {
            mediaRouter.addCallback(
                routeSelector,
                discoveryCallback,
                // ACTIVE_SCAN, not just REQUEST_DISCOVERY. This is the difference between the
                // picker working and the picker sitting on "Scanning..." forever: a passive
                // discovery request publishes routes but leaves per-device application
                // availability unresolved, so every route fails matchesSelector against a
                // categoryForCast(...) selector. An active scan resolves it. It is what the
                // Cast button's own dialog does while it is open, and it is expensive — which
                // is the entire reason §13.3 rule 5 exists and this is torn down on idle.
                MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or
                    MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN,
            )
            discovering = true
        }
        mainHandler.removeCallbacks(stopDiscoveryRunnable)
        mainHandler.postDelayed(stopDiscoveryRunnable, DISCOVERY_IDLE_MS)
    }

    @MainThread
    private fun stopDiscovery() {
        mainHandler.removeCallbacks(stopDiscoveryRunnable)
        if (discovering) {
            mediaRouter.removeCallback(discoveryCallback)
            discovering = false
        }
    }

    /**
     * The discovered Cast routes, in a **stable** order.
     *
     * Stability is not cosmetic here. The watch walks this list one index per message (§13.1)
     * and then selects by index, so an order that shifted between two calls would let the user
     * pick a device they never saw. `MediaRouter.getRoutes()` makes no ordering promise, so it
     * is sorted by name with the route id as a tiebreaker — the id is unique, which makes the
     * comparison total and the result reproducible even for two speakers with the same name.
     *
     * `isDefaultOrBluetooth` drops the phone's own speaker and any paired headset: they match
     * no Cast category in practice, but they are what `getRoutes()` returns when nothing else
     * is around, and offering "Phone" as a Cast target would be a bug users would report.
     */
    private fun discoveredRoutes(): List<MediaRouter.RouteInfo> {
        val selector = routeSelector
        val all = mediaRouter.routes
        val matching = all.filter {
            it.isEnabled && !it.isDefaultOrBluetooth && it.matchesSelector(selector)
        }
        // An empty list is the one failure mode the watch cannot explain: it renders
        // "Scanning..." forever and looks like a broken link. Saying how many routes were
        // seen and how many survived the filter separates "discovery found nothing" from
        // "the filter rejected everything", which is exactly the bug this line was added for.
        if (matching.isEmpty()) {
            Log.d(
                TAG,
                "no cast routes: ${all.size} known, 0 matched; " +
                    "selector empty=${selector.isEmpty} categories=${selector.controlCategories.size}",
            )
        }
        return matching.sortedWith(compareBy({ it.name }, { it.id }))
    }

    @MainThread
    override fun devices(): List<String> {
        startDiscovery()
        return discoveredRoutes().map { it.name }
    }

    /**
     * §13.3 — start a session on the device at [index].
     *
     * The router already checked the index against a count it got from [devices], but the list
     * is live and can shrink in between, so it is re-resolved here rather than trusted. A miss
     * is a failure, never a neighbouring device: silently casting to the wrong speaker is far
     * worse than an error the watch can show.
     *
     * Selecting the route is all this does. The `SessionManager` notices and starts the
     * session, `CastSessionObserver` publishes the STATUS that confirms it, and the watch
     * renders the new device name only then (§6.3). Nothing carries over from the old session
     * (§13.3 rule 6).
     */
    @MainThread
    override fun selectDevice(index: Int): Result<Unit> = runCatching {
        val routes = discoveredRoutes()
        val route = routes.getOrNull(index)
            ?: throw IllegalStateException("Device is no longer available")
        // NOT mediaRouter.selectRoute(). That ends whatever the device is playing and launches
        // this app's receiver in its place — the watch would stop the music just by being used
        // as a remote. DeviceLink connects to the device and joins the application already
        // running on it, launching nothing (protocol.md §13.3 rule 6).
        val castDevice = CastDevice.getFromBundle(route.extras)
            ?: throw IllegalStateException("Device details unavailable")
        DeviceLink.attachContext(context)
        DeviceLink.connect(castDevice)
    }

    @MainThread
    fun artToken(): Long = runCatching { tokenFor(artworkUrl()) }.getOrDefault(0L)

    /**
     * The URL of the artwork this app would send, or null when there is none it will use.
     *
     * **Never log the return value.** README_ARCH.md §13 forbids putting signed media URLs in
     * logs, and an artwork URL is the same kind of string: CDN-hosted cover art routinely
     * carries a signature or an account identifier in its query.
     *
     * ## Which image
     * `MediaMetadata.getImages(): List<WebImage>` (javap, play-services-cast 21.2.0 — the list
     * is on `MediaMetadata`, and `WebImage.getUrl(): Uri` / `getWidth()` / `getHeight()` are the
     * accessors) is ordered by the sender that loaded the media, smallest first by Cast
     * convention. The first entry is taken, deterministically: the watch renders at most 64
     * pixels on its longest edge (`ART_MAX_EDGE`), so the smallest offered image is both the
     * cheapest to fetch and entirely sufficient, and "always the first" is what keeps
     * [artToken] stable for a given track.
     *
     * ## Non-HTTPS artwork is treated as no artwork
     * [ArtFetcher] refuses to fetch anything but HTTPS, so returning a token for an `http://`
     * image would advertise artwork that can never arrive and cost the watch two doomed
     * `CMD_GET_ART` retries (§12.3). Failing closed here instead means the watch is told `0` and
     * asks for nothing.
     */
    @MainThread
    fun artworkUrl(): String? {
        // VERIFY: which images a receiver offers, and in what order, is the sender's choice, not
        // something the Cast SDK guarantees. Taking the first is deterministic (which is what
        // keeps artToken stable) and matches the smallest-first convention, but a receiver that
        // reorders them BETWEEN metadata updates for one track would churn the token. Needs a
        // real receiver; see app/README.md open item 12. WebImage.getWidth()/getHeight() exist
        // (javap) if picking by size ever turns out to be necessary — they are often 0.
        val metadata = if (DeviceLink.isConnected) {
            DeviceLink.mediaInfo?.metadata
        } else {
            session?.remoteMediaClient?.mediaInfo?.metadata
        }
        val images = metadata?.images ?: return null
        val uri = images.firstOrNull()?.url ?: return null
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        return uri.toString().takeIf { it.isNotEmpty() }
    }

    /**
     * A `uint32` art token for [url] — FNV-1a, 32-bit, never zero.
     *
     * A hash, not a counter: it has to be identical for the same image every time it is
     * computed, including after the process is restarted and across the several snapshots a
     * single track produces, and a counter would change on every read. FNV-1a is used rather
     * than `String.hashCode` because the JVM's is a weak 31× polynomial that collides readily on
     * strings sharing a long prefix — which is exactly what two cover-art URLs from one CDN
     * look like. A collision here is not a crash: it would show the watch the previous image, so
     * a good avalanche is worth the four lines.
     *
     * `0` is reserved for "no artwork" (§12.1), so a hash that lands on zero is nudged to 1.
     * The value is masked to 32 bits because `ART_TOKEN` is a `uint32` key; `StatusCodec` clamps
     * again on the way out.
     */
    private fun tokenFor(url: String?): Long {
        if (url.isNullOrEmpty()) return 0L
        var hash = FNV_OFFSET_BASIS
        for (byte in url.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (byte.toLong() and 0xFF)) * FNV_PRIME and UINT32_MASK
        }
        return if (hash == 0L) 1L else hash
    }

    /**
     * Loads media into the session this app owns — README_ARCH.md §10.
     *
     * Not part of [CastCommands]: the watch cannot ask for this, by design (README_ARCH.md
     * §14, "Sending arbitrary URLs or unvalidated commands from the watch" is an explicit
     * non-goal). It is driven only from [MainActivity]'s test-media field.
     *
     * The URL must be an HTTPS address the **Chromecast itself** can reach. A URL that only
     * resolves from the phone, a `localhost` address, or an authenticated endpoint without
     * receiver-compatible credentials will fail at the receiver, not here. Never log the
     * URL: it may be signed (README_ARCH.md §13).
     */
    @MainThread
    fun loadMedia(url: String, title: String): Result<Unit> = runCatching {
        val media = client ?: error("Select a Cast device first")

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, title)
        }
        val mediaInfo = MediaInfo.Builder(url)
            // Hardcoded for the MVP's single test clip. Anything beyond that must derive the
            // content type from trusted media metadata, not from the URL's file extension.
            .setContentType("video/mp4")
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setMetadata(metadata)
            .build()

        // `load(MediaLoadRequestData)` confirmed with javap against 21.2.0 (the older
        // `load(MediaInfo, boolean)` overloads still exist but are the deprecated shape).
        // Acceptance, not confirmation: the receiver may still reject the URL, the MIME type
        // or the DRM, and that surfaces through the media callbacks.
        media.load(MediaLoadRequestData.Builder().setMediaInfo(mediaInfo).build())
    }

    private companion object {
        private const val TAG = "CastController"

        /** How long discovery stays on after the last request from the watch (§13.3 rule 5). */
        private const val DISCOVERY_IDLE_MS = 8_000L

        /** Standard 32-bit FNV-1a parameters. */
        const val FNV_OFFSET_BASIS = 2_166_136_261L
        const val FNV_PRIME = 16_777_619L
        const val UINT32_MASK = 0xFFFF_FFFFL
    }
}
