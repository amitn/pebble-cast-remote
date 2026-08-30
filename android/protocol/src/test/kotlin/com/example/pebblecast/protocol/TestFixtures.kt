package com.example.pebblecast.protocol

/**
 * Shared helpers for the protocol tests. No test cases live here.
 */

/**
 * Every phone → watch key of protocol.md §1, plus the three keys every message carries.
 * A complete STATUS is exactly this set — no more (no watch → phone keys leak back) and no
 * fewer (§6.4: "No partial updates, so the watch never merges stale fields").
 */
internal val COMPLETE_STATUS_KEYS: Set<Int> = setOf(
    Protocol.KEY_PROTOCOL_VERSION,
    Protocol.KEY_MESSAGE_TYPE,
    Protocol.KEY_REQUEST_ID,
    Protocol.KEY_CAST_CONNECTED,
    Protocol.KEY_PLAYBACK_STATE,
    Protocol.KEY_VOLUME_PERCENT,
    Protocol.KEY_MUTED,
    Protocol.KEY_TITLE,
    Protocol.KEY_POSITION_SECONDS,
    Protocol.KEY_DURATION_SECONDS,
    Protocol.KEY_DEVICE_NAME,
    Protocol.KEY_ERROR_CODE,
    Protocol.KEY_ERROR_TEXT,
    // §12.1 - every STATUS carries the artwork token, 0 when there is none.
    Protocol.KEY_ART_TOKEN,
)

/** Every key an ART_CHUNK carries (protocol.md §12.1), plus the three every message carries. */
internal val ART_CHUNK_KEYS: Set<Int> = setOf(
    Protocol.KEY_PROTOCOL_VERSION,
    Protocol.KEY_MESSAGE_TYPE,
    Protocol.KEY_REQUEST_ID,
    Protocol.KEY_ART_TOKEN,
    Protocol.KEY_ART_TOTAL_BYTES,
    Protocol.KEY_ART_OFFSET,
    Protocol.KEY_ART_WIDTH,
    Protocol.KEY_ART_HEIGHT,
    Protocol.KEY_ART_FORMAT,
    Protocol.KEY_ART_DATA,
)

/** A plausible mid-playback snapshot; override just the field a test cares about. */
internal fun sampleSnapshot(
    connected: Boolean = true,
    deviceName: String = "Living Room TV",
    playbackState: PlaybackState = PlaybackState.PLAYING,
    volumePercent: Int = 40,
    muted: Boolean = false,
    title: String = "Big Buck Bunny",
    positionSeconds: Long = 12L,
    durationSeconds: Long = 596L,
    errorCode: Int = Protocol.ERROR_NONE,
    errorText: String = "",
    artToken: Long = 0L,
): CastSnapshot = CastSnapshot(
    connected = connected,
    deviceName = deviceName,
    playbackState = playbackState,
    volumePercent = volumePercent,
    muted = muted,
    title = title,
    positionSeconds = positionSeconds,
    durationSeconds = durationSeconds,
    errorCode = errorCode,
    errorText = errorText,
    artToken = artToken,
)

/** A well-formed watch → phone COMMAND dictionary. */
internal fun commandFields(
    command: Int,
    requestId: Int = 1,
    argument: Int? = null,
    version: Int = Protocol.VERSION,
    messageType: Int? = Protocol.MSG_COMMAND,
): Map<Int, Any?> = buildMap {
    put(Protocol.KEY_PROTOCOL_VERSION, version)
    if (messageType != null) put(Protocol.KEY_MESSAGE_TYPE, messageType)
    put(Protocol.KEY_REQUEST_ID, requestId)
    put(Protocol.KEY_COMMAND, command)
    if (argument != null) put(Protocol.KEY_ARGUMENT, argument)
}

/** A well-formed CMD_GET_ART dictionary (protocol.md §12.1). */
internal fun artCommandFields(
    maxEdge: Int? = 64,
    format: Int? = Protocol.ART_FORMAT_COLOR_8BIT,
    token: Long? = 7L,
    requestId: Int = 1,
    version: Int = Protocol.VERSION,
): Map<Int, Any?> = buildMap {
    put(Protocol.KEY_PROTOCOL_VERSION, version)
    put(Protocol.KEY_MESSAGE_TYPE, Protocol.MSG_COMMAND)
    put(Protocol.KEY_REQUEST_ID, requestId)
    put(Protocol.KEY_COMMAND, Protocol.CMD_GET_ART)
    if (maxEdge != null) put(Protocol.KEY_ARGUMENT, maxEdge)
    if (format != null) put(Protocol.KEY_ART_FORMAT, format)
    if (token != null) put(Protocol.KEY_ART_TOKEN, token)
}

/**
 * A pixel source built from a function of (x, y), so a test states the image it means rather
 * than a bitmap fixture. Colours are `0xAARRGGBB`, like `Bitmap.getPixel`.
 */
internal class TestArtSource(
    override val width: Int,
    override val height: Int,
    private val pixel: (Int, Int) -> Int,
) : ArtSource {
    override fun argb(x: Int, y: Int): Int {
        require(x in 0 until width && y in 0 until height) { "out of bounds pixel ($x, $y)" }
        return pixel(x, y)
    }
}

/** A source of one flat colour, given as `0xRRGGBB`. */
internal fun solidArt(width: Int, height: Int, rgb: Int): TestArtSource =
    TestArtSource(width, height) { _, _ -> 0xFF000000.toInt() or rgb }

/** UTF-8 byte length, which is the only length this protocol ever budgets in. */
internal fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

/**
 * True when [this] survives an encode/decode round trip unchanged, i.e. it holds no lone
 * surrogate and no partial sequence. A string cut mid-sequence would come back with U+FFFD or
 * '?' and fail this.
 */
internal fun String.isWellFormedUtf8(): Boolean {
    val bytes = toByteArray(Charsets.UTF_8)
    return String(bytes, Charsets.UTF_8) == this && !contains('\uFFFD')
}
