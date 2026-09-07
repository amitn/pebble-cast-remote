package com.example.pebblecast

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.annotation.MainThread
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.RemoteMediaPlayer
import com.google.android.gms.common.api.GoogleApiClient

/**
 * A connection to one Cast device that **observes and controls whatever is already playing on
 * it**, without taking it over (protocol.md §13).
 *
 * ## Why this exists instead of a CastSession
 * The Cast Application Framework — `CastContext`, `SessionManager`, `RemoteMediaClient` — can
 * only drive a session it owns. Selecting a route through it ends whatever was running and
 * launches this app's receiver in its place, which is exactly the behaviour that made the
 * watch stop the music. There is no CAF call that says "join what is already there".
 *
 * The older base API does have one. `Cast.CastApi.joinApplication(client)` with **no
 * application id** joins the receiver application that is currently running, whatever it is,
 * and `RemoteMediaPlayer` then speaks the standard media namespace to it. Nothing is launched
 * and nothing is stopped.
 *
 * ## The deprecation trade
 * `GoogleApiClient`, `Cast.CastApi` and `RemoteMediaPlayer` are deprecated in favour of CAF.
 * They still ship in play-services-cast 21.2.0 and every symbol used here was checked with
 * `javap` against that artifact. The trade is deliberate: the supported replacement cannot
 * express "control without owning", which is the entire requirement.
 *
 * ## What it cannot do
 * Only receivers that implement the standard Cast media namespace answer `RemoteMediaPlayer`.
 * A receiver using a proprietary protocol (Spotify Connect, YouTube's lounge protocol) will
 * connect and report a running application while refusing media control. That shows up as a
 * connected link with no media rather than as a failure, which is the honest rendering: the
 * volume still works, because volume is a *device* operation and never goes through the app.
 *
 * ## One per process
 * `CastController` is constructed three times over (StatusPushService, PebbleListenerService,
 * MainActivity), so this is an `object`. A per-controller connection would leave the service
 * handling the watch's buttons holding a different link from the one publishing status.
 */
object DeviceLink {

    private const val TAG = "DeviceLink"

    private val player = RemoteMediaPlayer()

    private var client: GoogleApiClient? = null
    private var device: CastDevice? = null

    /** True once [Cast.CastApi.joinApplication] has succeeded and the media channel is open. */
    private var joined: Boolean = false

    /**
     * Notified whenever anything the watch renders may have changed — volume, media status,
     * the running application, the connection itself.
     *
     * `CastSessionObserver` registers here so a change on the device reaches the watch through
     * the same publish path as a change to a session this app owns.
     */
    private val listeners = mutableSetOf<() -> Unit>()

    @MainThread
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    @MainThread
    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    private fun notifyChanged() {
        // Copy: a listener may remove itself while being notified.
        for (listener in listeners.toList()) {
            runCatching { listener() }.onFailure {
                Log.w(TAG, "listener threw: ${it.javaClass.simpleName}")
            }
        }
    }

    init {
        player.setOnStatusUpdatedListener { notifyChanged() }
        player.setOnMetadataUpdatedListener { notifyChanged() }
    }

    // ---- state the snapshot reads ---------------------------------------------------------

    val isConnected: Boolean
        get() = client?.isConnected == true

    /** Connected *and* speaking the media namespace, i.e. play/pause can be expected to work. */
    val hasMediaChannel: Boolean
        get() = isConnected && joined

    val deviceName: String
        get() = device?.friendlyName.orEmpty()

    val mediaInfo: MediaInfo?
        get() = if (hasMediaChannel) runCatching { player.mediaInfo }.getOrNull() else null

    val playerState: Int
        get() = runCatching { player.mediaStatus?.playerState ?: 0 }.getOrDefault(0)

    val positionMs: Long
        get() = runCatching { player.approximateStreamPosition }.getOrDefault(0L)

    val durationMs: Long
        get() = runCatching { player.streamDuration }.getOrDefault(0L)

    /**
     * **Device** volume, not stream volume.
     *
     * This is a receiver-level operation that does not go through the running application, so
     * it works even on a receiver whose media protocol is proprietary and unreadable.
     */
    val volume: Double
        get() = client?.let { c -> runCatching { CastApiBridge.getVolume(c) }.getOrDefault(0.0) }
            ?: 0.0

    val isMute: Boolean
        get() = client?.let { c -> runCatching { CastApiBridge.isMute(c) }.getOrDefault(false) }
            ?: false

    // ---- connection lifetime ---------------------------------------------------------------

    /**
     * Connect to [target] and join whatever it is already running.
     *
     * Reconnecting to the device already linked is a no-op, so a retried `CMD_SELECT_DEVICE`
     * cannot tear a working link down and build it again (protocol.md §13.3 rule 3).
     */
    @MainThread
    fun connect(target: CastDevice) {
        if (device?.deviceId == target.deviceId && isConnected) {
            return
        }
        disconnect()
        device = target

        val listener = object : Cast.Listener() {
            override fun onVolumeChanged() = notifyChanged()
            override fun onApplicationStatusChanged() = notifyChanged()
            override fun onApplicationMetadataChanged(metadata: ApplicationMetadata?) =
                notifyChanged()

            override fun onApplicationDisconnected(statusCode: Int) {
                // The receiver application went away — someone stopped casting, or switched
                // apps. The device link itself is still up, so the volume keeps working.
                joined = false
                notifyChanged()
            }
        }

        val connected = object : GoogleApiClient.ConnectionCallbacks {
            override fun onConnected(hint: Bundle?) = joinRunningApplication()
            override fun onConnectionSuspended(cause: Int) {
                joined = false
                notifyChanged()
            }
        }

        client = runCatching {
            GoogleApiClient.Builder(appContext ?: error("DeviceLink has no context"))
                .addApi(Cast.API, Cast.CastOptions.Builder(target, listener).build())
                .addConnectionCallbacks(connected)
                .addOnConnectionFailedListener {
                    Log.w(TAG, "connection failed: ${it.errorCode}")
                    joined = false
                    notifyChanged()
                }
                .build()
        }.getOrElse {
            Log.w(TAG, "could not build client: ${it.javaClass.simpleName}")
            null
        }

        client?.connect()
        notifyChanged()
    }

    /**
     * Join the application already running on the device, launching nothing.
     *
     * `joinApplication(client)` with no application id is the call that makes this whole class
     * possible. [Cast.ApplicationConnectionResult.getWasLaunched] is checked rather than
     * trusted: if it ever comes back true this has started a receiver on someone's speaker,
     * which is the one outcome the feature exists to avoid, and it should be visible in a log
     * rather than inferred later from a confused user.
     */
    private fun joinRunningApplication() {
        val c = client ?: return
        CastApiBridge.joinApplication(c).setResultCallback { result ->
            if (!result.status.isSuccess) {
                // Nothing is running on the device, or it refused the join. Not an error: the
                // link is still good for volume, and the watch renders "nothing playing".
                joined = false
                notifyChanged()
                return@setResultCallback
            }
            if (result.wasLaunched) {
                Log.w(TAG, "joinApplication launched a receiver; it should only ever join")
            }
            joined = true
            runCatching {
                CastApiBridge.setMediaCallbacks(c, player)
                player.requestStatus(c)
            }.onFailure {
                // A receiver with a proprietary media protocol refuses the namespace. Volume
                // still works; media control does not. Reported, not thrown.
                Log.w(TAG, "no media channel: ${it.javaClass.simpleName}")
                joined = false
            }
            notifyChanged()
        }
    }

    /**
     * Drop the link, leaving whatever is playing exactly as it was.
     *
     * `leaveApplication` and **never** `stopApplication`: stopping would end the very session
     * this class exists to avoid disturbing.
     */
    @MainThread
    fun disconnect() {
        val c = client
        client = null
        device = null
        joined = false
        if (c == null) return
        runCatching {
            if (c.isConnected) {
                CastApiBridge.removeMediaCallbacks(c)
                CastApiBridge.leaveApplication(c)
            }
            c.disconnect()
        }.onFailure { Log.w(TAG, "disconnect: ${it.javaClass.simpleName}") }
        notifyChanged()
    }

    // ---- control ---------------------------------------------------------------------------

    fun play(): Result<Unit> = withMedia { c -> player.play(c) }

    fun pause(): Result<Unit> = withMedia { c -> player.pause(c) }

    fun seekTo(positionMs: Long): Result<Unit> = withMedia { c -> player.seek(c, positionMs) }

    /** Device volume, `0.0..1.0`. Works without a media channel. */
    fun setVolume(level: Double): Result<Unit> = withClient { c ->
        CastApiBridge.setVolume(c, level.coerceIn(0.0, 1.0))
    }

    fun setMute(muted: Boolean): Result<Unit> = withClient { c -> CastApiBridge.setMute(c, muted) }

    private inline fun withClient(block: (GoogleApiClient) -> Unit): Result<Unit> {
        val c = client
        if (c == null || !c.isConnected) {
            return Result.failure(IllegalStateException("No device selected"))
        }
        return runCatching { block(c) }
    }

    private inline fun withMedia(block: (GoogleApiClient) -> Unit): Result<Unit> {
        if (!hasMediaChannel) {
            return Result.failure(IllegalStateException("Device is not controllable"))
        }
        return withClient(block)
    }

    /**
     * Set once, from any [CastController]. `GoogleApiClient.Builder` needs a Context and this
     * object outlives every one of them, so it holds the application context only — never an
     * Activity, which would leak it for the life of the process.
     */
    @Volatile
    private var appContext: Context? = null

    fun attachContext(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }
}
