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
    // Keys 5–9, 18–19 and 22+ are reserved. A receiver ignores unknown keys.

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

    // ---- §2 Message types --------------------------------------------------------------

    /** watch → phone. */
    const val MSG_COMMAND: Int = 1

    /** phone → watch. A complete snapshot; never a partial update (§6.4). */
    const val MSG_STATUS: Int = 2

    /** phone → watch. */
    const val MSG_ACK: Int = 3

    /** phone → watch. Always carries a complete snapshot too, so the watch is never stuck. */
    const val MSG_ERROR: Int = 4

    // ---- §3 Commands -------------------------------------------------------------------

    /** No argument. Never fails, always answered with a STATUS, exempt from dedup (§6.2). */
    const val CMD_GET_STATUS: Int = 1

    /** No argument. */
    const val CMD_TOGGLE_PLAY_PAUSE: Int = 2

    /** Signed percentage points. The watch sends ±5; the receiver clamps to ±20. */
    const val CMD_VOLUME_DELTA: Int = 3

    /** No argument. */
    const val CMD_TOGGLE_MUTE: Int = 4

    /** Signed seconds. Phase 2 — the receiver answers [ERROR_UNSUPPORTED] for now. */
    const val CMD_SEEK_DELTA: Int = 5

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

    // ---- §7 String budgets -------------------------------------------------------------
    //
    // These are the C buffer sizes, so they INCLUDE the terminating NUL. A JVM String has no
    // NUL, so every call site passes `<limit> - 1` to truncateUtf8 (see StatusCodec).

    /** `char title[60]` on the watch. */
    const val TITLE_MAX_BYTES: Int = 60

    /** `char device_name[32]` on the watch. */
    const val DEVICE_NAME_MAX_BYTES: Int = 32

    /** `char error_text[48]` on the watch. */
    const val ERROR_TEXT_MAX_BYTES: Int = 48
}
