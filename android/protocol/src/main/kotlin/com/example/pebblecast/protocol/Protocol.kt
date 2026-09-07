package com.example.pebblecast.protocol

import java.util.UUID

/**
 * The wire contract, transcribed from `protocol/protocol.md` §0–§5.
 *
 * Everything here is a plain constant: no Android types, no PebbleKit types, no Cast types.
 * The app module maps these Ints onto whatever `PebbleDictionaryItem` shapes the pinned
 * PebbleKit release uses; this module never learns about that.
 */
object Protocol {

    /**
     * protocol.md §0. This literal appears in exactly two places in the repository — here and
     * `watch/package.json` — and a test on each side asserts it, so drift fails a test instead
     * of silently producing an app that no watch can talk to.
     */
    val APP_UUID: UUID = UUID.fromString("0ebdd2a5-36fa-46c8-9bb5-f398e486a1be")

    /** protocol.md §0. Sent in every message and checked on every received message. */
    const val VERSION: Int = 1

    // ---- §1 Keys -----------------------------------------------------------------------
    // Keys 5–9, 19 and 28+ are reserved. A receiver ignores unknown keys.

    /** `uint8`, both directions. Always [VERSION] for this revision. */
    const val KEY_PROTOCOL_VERSION: Int = 0

    /** `uint8`, both directions. One of the `MSG_*` values. */
    const val KEY_MESSAGE_TYPE: Int = 1

    /** `uint32`, both directions. Correlates a command with its result. */
    const val KEY_REQUEST_ID: Int = 2

    /** `uint8`, watch → phone. One of the `CMD_*` values. */
    const val KEY_COMMAND: Int = 3

    /** `int32`, watch → phone. Command argument; absent means 0. */
    const val KEY_ARGUMENT: Int = 4

    /** `uint8`, phone → watch. 0 / 1. */
    const val KEY_CAST_CONNECTED: Int = 10

    /** `uint8`, phone → watch. A [PlaybackState.code]. */
    const val KEY_PLAYBACK_STATE: Int = 11

    /** `uint8`, phone → watch. `0..100`, clamped by the sender. */
    const val KEY_VOLUME_PERCENT: Int = 12

    /** `uint8`, phone → watch. 0 / 1. */
    const val KEY_MUTED: Int = 13

    /** string, phone → watch. UTF-8, ≤ [TITLE_MAX_BYTES] including the C NUL. */
    const val KEY_TITLE: Int = 14

    /** `uint32`, phone → watch. Approximate. */
    const val KEY_POSITION_SECONDS: Int = 15

    /** `uint32`, phone → watch. 0 = unknown or live. */
    const val KEY_DURATION_SECONDS: Int = 16

    /** string, phone → watch. UTF-8, ≤ [DEVICE_NAME_MAX_BYTES] including the C NUL. */
    const val KEY_DEVICE_NAME: Int = 17

    /** `uint8`, phone → watch. One of the `ERROR_*` values. */
    const val KEY_ERROR_CODE: Int = 20

    /** string, phone → watch. UTF-8, ≤ [ERROR_TEXT_MAX_BYTES] including the C NUL. */
    const val KEY_ERROR_TEXT: Int = 21

    // §12 album art. ART_TOKEN travels both ways: it is in every STATUS and the watch echoes
    // the one it is asking for back in CMD_GET_ART, so a chunk for stale artwork is droppable.

    /** `uint32`, both directions. Identifies the current artwork; `0` = none (§12.1). */
    const val KEY_ART_TOKEN: Int = 18

    /** `uint32`, phone → watch. Size of the whole image payload, known before the first chunk. */
    const val KEY_ART_TOTAL_BYTES: Int = 22

    /** `uint32`, phone → watch. Byte offset of this chunk; chunks ascend (§12.1). */
    const val KEY_ART_OFFSET: Int = 23

    /** bytes, phone → watch. This chunk's slice of the payload. */
    const val KEY_ART_DATA: Int = 24

    /** `uint8`, phone → watch. Pixels; `1..`[ART_MAX_EDGE]. */
    const val KEY_ART_WIDTH: Int = 25

    /** `uint8`, phone → watch. Pixels; `1..`[ART_MAX_EDGE]. */
    const val KEY_ART_HEIGHT: Int = 26

    /** `uint8`, both directions. [ART_FORMAT_COLOR_8BIT] or [ART_FORMAT_BW_1BIT] (§12.2). */
    const val KEY_ART_FORMAT: Int = 27

    // §13 device enumeration. All three travel phone → watch on an ordinary STATUS, so the
    // §6.4 "every reply is a complete STATUS" invariant survives the addition.

    /** `uint8`, phone → watch. Cast devices discovered right now, capped at [DEVICE_LIST_MAX]. */
    const val KEY_DEVICE_COUNT: Int = 28

    /** `uint8`, phone → watch. Which device [KEY_DEVICE_LIST_NAME] describes. */
    const val KEY_DEVICE_INDEX: Int = 29

    /**
     * string, phone → watch. UTF-8, ≤ [DEVICE_NAME_MAX_BYTES] including the C NUL.
     *
     * Deliberately **not** [KEY_DEVICE_NAME]: in one message 17 is "the device this session is
     * on" and 30 is "the name of the device at [KEY_DEVICE_INDEX]" (§13.2).
     */
    const val KEY_DEVICE_LIST_NAME: Int = 30

    // ---- §2 Message types --------------------------------------------------------------

    /** watch → phone. */
    const val MSG_COMMAND: Int = 1

    /** phone → watch. A complete snapshot; never a partial update (§6.4). */
    const val MSG_STATUS: Int = 2

    /** phone → watch. */
    const val MSG_ACK: Int = 3

    /** phone → watch. Always carries a complete snapshot too, so the watch is never stuck. */
    const val MSG_ERROR: Int = 4

    /** phone → watch. One slice of an artwork payload (§12.1). Never sent unsolicited. */
    const val MSG_ART_CHUNK: Int = 5

    // ---- §3 Commands -------------------------------------------------------------------

    /** No argument. Never fails, always answered with a STATUS, exempt from dedup (§6.2). */
    const val CMD_GET_STATUS: Int = 1

    /** No argument. */
    const val CMD_TOGGLE_PLAY_PAUSE: Int = 2

    /** Signed percentage points. The watch sends ±5; the receiver clamps to ±20. */
    const val CMD_VOLUME_DELTA: Int = 3

    /** No argument. */
    const val CMD_TOGGLE_MUTE: Int = 4

    /** Signed seconds. The receiver clamps to ±300 and saturates into `[0, duration]`. */
    const val CMD_SEEK_DELTA: Int = 5

    /**
     * Argument is the longest edge in pixels the watch wants (`1..`[ART_MAX_EDGE]); the message
     * also carries [KEY_ART_FORMAT] and [KEY_ART_TOKEN] (§12.1).
     *
     * Idempotent, like [CMD_GET_STATUS]: exempt from duplicate suppression, because a retry of
     * a transfer that died mid-run must be answered rather than swallowed (§12.3).
     */
    const val CMD_GET_ART: Int = 6

    /**
     * Asks for one entry of the device list, index in `ARGUMENT` (§13.1).
     *
     * Idempotent, like [CMD_GET_STATUS] and [CMD_GET_ART]: exempt from duplicate suppression,
     * because it changes nothing and a retry has to be answered rather than swallowed (§13.3).
     */
    const val CMD_LIST_DEVICES: Int = 7

    /**
     * Starts a session on the device at the index in `ARGUMENT` (§13.3).
     *
     * State-changing, so it *does* participate in duplicate suppression: a retried select must
     * not tear the session down and rebuild it a second time.
     */
    const val CMD_SELECT_DEVICE: Int = 8

    // ---- §5 Error codes ----------------------------------------------------------------

    /** No error. Never sent as an error, but present in every STATUS as key 20. */
    const val ERROR_NONE: Int = 0

    /** Watch and phone disagree on the protocol version. */
    const val ERROR_VERSION_MISMATCH: Int = 1

    /** No Cast session; the user must pick a device on the phone. */
    const val ERROR_NO_SESSION: Int = 2

    /** A session exists but nothing controllable is loaded. */
    const val ERROR_NO_MEDIA: Int = 3

    /** Cast rejected the request, or it threw. */
    const val ERROR_COMMAND_FAILED: Int = 4

    /** Unknown command, or a known one not implemented yet. */
    const val ERROR_UNSUPPORTED: Int = 5

    /** A required key was missing or wrong-typed. */
    const val ERROR_MALFORMED: Int = 6

    /**
     * The requested artwork exceeds [ART_MAX_BYTES] at the requested size (§12.4).
     *
     * Refused, never truncated: a torn image is worse than no image, and artwork is decorative
     * so the watch simply renders nothing (§12.3).
     */
    const val ERROR_ART_TOO_LARGE: Int = 7

    // ---- §7 String budgets -------------------------------------------------------------
    //
    // These are the C buffer sizes, so they INCLUDE the terminating NUL. A JVM String has no
    // NUL, so every call site passes `<limit> - 1` to truncateUtf8 (see StatusCodec).

    /** `char title[60]` on the watch. */
    const val TITLE_MAX_BYTES: Int = 60

    /** `char device_name[32]` on the watch. */
    const val DEVICE_NAME_MAX_BYTES: Int = 32

    /**
     * Most devices the watch will list (§13.3). The watch holds the list in a fixed-size array
     * with no allocator, so this is a hard cap on both sides rather than a display hint.
     */
    const val DEVICE_LIST_MAX: Int = 24

    /** `char error_text[48]` on the watch. */
    const val ERROR_TEXT_MAX_BYTES: Int = 48

    // ---- §12 Album art -----------------------------------------------------------------

    /**
     * Longest edge of a transferred image, in pixels (§12.3). A larger request is clamped
     * rather than refused, so a future watch asking for 200 gets 64 instead of an error.
     */
    const val ART_MAX_EDGE: Int = 64

    /**
     * Largest whole payload, in bytes (§12.3). Exactly [ART_MAX_EDGE]² — a full-size
     * [ART_FORMAT_COLOR_8BIT] square is the biggest thing the clamp can produce.
     */
    const val ART_MAX_BYTES: Int = 4096

    /**
     * §12.2 format 1: one byte per pixel, row-major, no row padding. The byte is a Pebble
     * `GColor8` — `a:2 r:2 g:2 b:2` — so an opaque pixel is `0xC0 or (r shl 4) or (g shl 2) or b`.
     */
    const val ART_FORMAT_COLOR_8BIT: Int = 1

    /**
     * §12.2 format 2: one bit per pixel, row-major, MSB first, each row padded to a whole byte.
     * `1` = white. For Aplite and Diorite.
     */
    const val ART_FORMAT_BW_1BIT: Int = 2
}
