package com.example.pebblecast.protocol

/**
 * The phone's snapshot of the Cast world — the STATUS payload before clamping and truncation
 * (protocol.md §8). The app module fills this in from `CastSession` / `RemoteMediaClient`; this
 * module never sees a Cast type.
 *
 * [errorCode] and [errorText] describe a *standing* condition the phone wants shown (no
 * session, no media), not the outcome of the command being answered — [CommandRouter] overlays
 * a per-command error on top of the snapshot.
 */
data class CastSnapshot(
    val connected: Boolean,
    val deviceName: String,
    val playbackState: PlaybackState,
    val volumePercent: Int,
    val muted: Boolean,
    val title: String,
    val positionSeconds: Long,
    val durationSeconds: Long,
    val errorCode: Int = Protocol.ERROR_NONE,
    val errorText: String = "",
    /**
     * protocol.md §12.1 — a non-zero id for the artwork of the current media, `0` when there is
     * none. It changes if and only if the image changes, which is the whole of the watch's
     * "do I already have this?" test: the watch never re-fetches across a pause or a volume
     * change. Defaulted so a caller with no artwork story says nothing and means `0`.
     */
    val artToken: Long = 0L,
)

/**
 * Builds the phone → watch field map: clamps, truncates, and always emits every key.
 *
 * protocol.md §6.4: "A STATUS is a complete snapshot. Every phone → watch key in §1 is present
 * in it. No partial updates, so the watch never merges stale fields." [encode] therefore has no
 * conditional keys at all.
 *
 * Value types in the returned map, which the app module maps onto `PebbleDictionaryItem`:
 *  * `Int` for every `uint8` key — always already in range for a `uint8`;
 *  * `Long` for every `uint32` key — always already in `0..4294967295`;
 *  * `String` for every text key — already truncated on a UTF-8 boundary to fit the watch's
 *    C buffer *including* its NUL.
 */
object StatusCodec {

    /** Largest value a `uint32` key can carry. */
    private const val UINT32_MAX = 0xFFFF_FFFFL

    /** Complete STATUS for [snapshot], answering [requestId]. */
    fun encode(snapshot: CastSnapshot, requestId: Long): Map<Int, Any> = mapOf(
        Protocol.KEY_PROTOCOL_VERSION to Protocol.VERSION,
        Protocol.KEY_MESSAGE_TYPE to Protocol.MSG_STATUS,
        Protocol.KEY_REQUEST_ID to clampUInt32(requestId),
        Protocol.KEY_CAST_CONNECTED to boolToUInt8(snapshot.connected),
        Protocol.KEY_PLAYBACK_STATE to snapshot.playbackState.code,
        Protocol.KEY_VOLUME_PERCENT to Clamp.volumePercent(snapshot.volumePercent),
        Protocol.KEY_MUTED to boolToUInt8(snapshot.muted),
        // -1 on every budget: the C side sizes its buffer including the terminating NUL, a JVM
        // String has none (protocol.md §8).
        Protocol.KEY_TITLE to truncateUtf8(snapshot.title, Protocol.TITLE_MAX_BYTES - 1),
        Protocol.KEY_POSITION_SECONDS to clampUInt32(snapshot.positionSeconds),
        Protocol.KEY_DURATION_SECONDS to clampUInt32(snapshot.durationSeconds),
        Protocol.KEY_DEVICE_NAME to truncateUtf8(snapshot.deviceName, Protocol.DEVICE_NAME_MAX_BYTES - 1),
        Protocol.KEY_ERROR_CODE to snapshot.errorCode,
        Protocol.KEY_ERROR_TEXT to truncateUtf8(snapshot.errorText, Protocol.ERROR_TEXT_MAX_BYTES - 1),
        // §12.1 — every STATUS carries the token, because that is what the watch compares
        // against the artwork it is already holding. 0 means "no artwork".
        Protocol.KEY_ART_TOKEN to clampUInt32(snapshot.artToken),
    )

    /**
     * The error-carrying fields only: version, message type, request id, error code, error text.
     *
     * This is deliberately a PARTIAL map. protocol.md §11.1 says an error reply is
     * `encodeError(...)` "merged over a best-effort snapshot", so these fields have to overlay
     * a complete [encode] result rather than replace it — otherwise the overlay would blank the
     * device name, title and volume the watch is showing. [CommandRouter.handle] does that
     * merge and so always returns every phone → watch key (§6.4).
     */
    fun encodeError(errorCode: Int, errorText: String, requestId: Long): Map<Int, Any> = mapOf(
        Protocol.KEY_PROTOCOL_VERSION to Protocol.VERSION,
        Protocol.KEY_MESSAGE_TYPE to Protocol.MSG_ERROR,
        Protocol.KEY_REQUEST_ID to clampUInt32(requestId),
        Protocol.KEY_ERROR_CODE to errorCode,
        Protocol.KEY_ERROR_TEXT to truncateUtf8(errorText, Protocol.ERROR_TEXT_MAX_BYTES - 1),
    )

    private fun boolToUInt8(value: Boolean): Int = if (value) 1 else 0

    private fun clampUInt32(value: Long): Long = value.coerceIn(0L, UINT32_MAX)
}
