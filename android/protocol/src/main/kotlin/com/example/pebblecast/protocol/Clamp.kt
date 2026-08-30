package com.example.pebblecast.protocol

/**
 * Range clamping, per protocol.md §1 (volume is `0..100`) and §3 (a volume delta is clamped to
 * ±20 by the receiver, whatever the watch asked for).
 *
 * Every incoming dictionary is untrusted, so clamping happens on the phone even though the
 * watch already limits itself to ±5.
 */
object Clamp {

    /** Inclusive lower bound of a volume delta, in percentage points (protocol.md §3). */
    private const val VOLUME_DELTA_MIN = -20

    /** Inclusive upper bound of a volume delta, in percentage points (protocol.md §3). */
    private const val VOLUME_DELTA_MAX = 20

    /** Clamp to the `0..100` the `uint8` VOLUME_PERCENT key can carry. */
    fun volumePercent(value: Int): Int = value.coerceIn(0, 100)

    /** Clamp to `-20..+20` percentage points. */
    fun volumeDelta(value: Int): Int = value.coerceIn(VOLUME_DELTA_MIN, VOLUME_DELTA_MAX)
}
