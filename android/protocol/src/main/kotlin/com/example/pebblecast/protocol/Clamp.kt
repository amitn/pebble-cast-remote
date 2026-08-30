package com.example.pebblecast.protocol

/**
 * Range clamping, per protocol.md §1 (volume is `0..100`) and §3 (a volume delta is clamped to
 * ±20 and a seek delta to ±300 by the receiver, whatever the watch asked for).
 *
 * Every incoming dictionary is untrusted, so clamping happens on the phone even though the
 * watch already limits itself to ±5 and ±30.
 *
 * These are *delta* clamps only. Where a seek lands — saturating into `[0, duration]` rather
 * than erroring, and refusing live media (§3) — needs a duration this module never sees, so it
 * belongs to the `CastCommands` implementation in the app module, not here.
 */
object Clamp {

    /** Inclusive lower bound of a volume delta, in percentage points (protocol.md §3). */
    private const val VOLUME_DELTA_MIN = -20

    /** Inclusive upper bound of a volume delta, in percentage points (protocol.md §3). */
    private const val VOLUME_DELTA_MAX = 20

    /** Inclusive lower bound of a seek delta, in seconds (protocol.md §3). */
    private const val SEEK_DELTA_MIN = -300

    /** Inclusive upper bound of a seek delta, in seconds (protocol.md §3). */
    private const val SEEK_DELTA_MAX = 300

    /** Clamp to the `0..100` the `uint8` VOLUME_PERCENT key can carry. */
    fun volumePercent(value: Int): Int = value.coerceIn(0, 100)

    /** Clamp to `-20..+20` percentage points. */
    fun volumeDelta(value: Int): Int = value.coerceIn(VOLUME_DELTA_MIN, VOLUME_DELTA_MAX)

    /** Clamp to `-300..+300` seconds. */
    fun seekDelta(value: Int): Int = value.coerceIn(SEEK_DELTA_MIN, SEEK_DELTA_MAX)

    /**
     * Absolute seek target in milliseconds, saturated into `[0, durationMs]` (protocol.md §3):
     * holding the button near either end saturates rather than failing.
     *
     * Returns `null` when the media cannot be seeked at all — `durationMs <= 0` is live or
     * unknown-length media, which the caller must fail with `ERROR_COMMAND_FAILED`. Cast
     * reports live streams as `MediaInfo.UNKNOWN_DURATION`, which is negative, hence `<= 0`.
     *
     * This lives here rather than in the app module only so it can be tested: it is three
     * integers and no SDK. `CommandRouter` never calls it — it cannot see a duration.
     */
    fun seekTargetMs(positionMs: Long, durationMs: Long, deltaSeconds: Int): Long? {
        if (durationMs <= 0L) return null
        val target = positionMs + deltaSeconds.toLong() * 1000L
        return target.coerceIn(0L, durationMs)
    }
}
