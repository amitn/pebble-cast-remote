package com.example.pebblecast.protocol

/**
 * protocol.md §4. The playback states this protocol revision models.
 *
 * [UNKNOWN] is a display state, not an error: it means the phone saw a Cast player state this
 * revision does not model, and the watch should say so rather than guess.
 */
enum class PlaybackState(val code: Int) {
    IDLE(0),
    PLAYING(1),
    PAUSED(2),
    BUFFERING(3),
    UNKNOWN(4);

    companion object {
        /** The state with this wire [code], or [UNKNOWN] for a code this revision does not model. */
        fun fromCode(code: Int): PlaybackState = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}
