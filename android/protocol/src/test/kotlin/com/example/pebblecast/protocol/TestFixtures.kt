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
