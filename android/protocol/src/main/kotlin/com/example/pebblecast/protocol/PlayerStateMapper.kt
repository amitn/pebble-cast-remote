package com.example.pebblecast.protocol

/**
 * Maps a Cast `MediaStatus.PLAYER_STATE_*` int onto a [PlaybackState] without importing the
 * Cast SDK — that import would drag Android into this pure-JVM build (protocol.md §8).
 *
 * The integers are hardcoded from protocol.md §8:
 * `UNKNOWN=0, IDLE=1, PLAYING=2, PAUSED=3, BUFFERING=4, LOADING=5`.
 */
object PlayerStateMapper {

    private const val CAST_PLAYER_STATE_UNKNOWN = 0
    private const val CAST_PLAYER_STATE_IDLE = 1
    private const val CAST_PLAYER_STATE_PLAYING = 2
    private const val CAST_PLAYER_STATE_PAUSED = 3
    private const val CAST_PLAYER_STATE_BUFFERING = 4
    private const val CAST_PLAYER_STATE_LOADING = 5

    /**
     * `LOADING` collapses to [PlaybackState.BUFFERING] (the watch has no separate word for it)
     * and anything unrecognised — a state added by a future Cast SDK — becomes
     * [PlaybackState.UNKNOWN] rather than being guessed at.
     */
    fun fromCastPlayerState(castState: Int): PlaybackState = when (castState) {
        CAST_PLAYER_STATE_IDLE -> PlaybackState.IDLE
        CAST_PLAYER_STATE_PLAYING -> PlaybackState.PLAYING
        CAST_PLAYER_STATE_PAUSED -> PlaybackState.PAUSED
        CAST_PLAYER_STATE_BUFFERING -> PlaybackState.BUFFERING
        CAST_PLAYER_STATE_LOADING -> PlaybackState.BUFFERING
        CAST_PLAYER_STATE_UNKNOWN -> PlaybackState.UNKNOWN
        else -> PlaybackState.UNKNOWN
    }
}
