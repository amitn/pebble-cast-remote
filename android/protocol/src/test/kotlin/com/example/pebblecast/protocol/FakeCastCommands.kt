package com.example.pebblecast.protocol

/**
 * A counting stand-in for the Cast SDK, so [CommandRouter]'s side effects can be asserted
 * without a device (protocol.md §11).
 *
 * It counts every verb, records every volume and seek delta it was handed, and — when a command
 * is configured to succeed — moves its own snapshot, so a test can prove that a suppressed retry
 * really did leave the volume where it was.
 *
 * Its [seek] is deliberately naive: the real implementation in the app module saturates into
 * `[0, duration]` and refuses live media (protocol.md §3), but that is policy on the far side of
 * the seam, and asserting it here would test the fake rather than [CommandRouter].
 */
internal class FakeCastCommands(
    var currentSnapshot: CastSnapshot = sampleSnapshot(),
    var playPauseResult: Result<Unit> = Result.success(Unit),
    var volumeResult: Result<Unit> = Result.success(Unit),
    var muteResult: Result<Unit> = Result.success(Unit),
    var seekResult: Result<Unit> = Result.success(Unit),
    var selectDeviceResult: Result<Unit> = Result.success(Unit),
    /** What [devices] reports. Mutable so a test can shrink the list mid-conversation (§13.3). */
    var discoveredDevices: List<String> = emptyList(),
) : CastCommands {

    var playPauseCalls: Int = 0
        private set

    var volumeCalls: Int = 0
        private set

    var muteCalls: Int = 0
        private set

    var seekCalls: Int = 0
        private set

    var snapshotCalls: Int = 0
        private set

    var selectDeviceCalls: Int = 0
        private set

    var devicesCalls: Int = 0
        private set

    /** Every delta the router passed to [changeVolume], in order, after its own clamping. */
    val volumeDeltas: MutableList<Int> = mutableListOf()

    /** Every delta the router passed to [seek], in order, after its own clamping. */
    val seekDeltas: MutableList<Int> = mutableListOf()

    /** When set, the state-changing verbs throw this instead of returning a Result. */
    var throwOnCommand: Throwable? = null

    /** When set, [snapshot] throws this — the app's `snapshot()` reaches into the Cast SDK. */
    var throwOnSnapshot: Throwable? = null

    /** When set, [devices] throws this — enumerating routes touches the Cast SDK too (§13). */
    var throwOnDevices: Throwable? = null

    /** Every index the router passed to [selectDevice], in order. */
    val selectedIndices: MutableList<Int> = mutableListOf()

    /** Every state-changing call, however it ended. */
    val totalCommandCalls: Int
        get() = playPauseCalls + volumeCalls + muteCalls + seekCalls + selectDeviceCalls

    override fun togglePlayPause(): Result<Unit> {
        playPauseCalls++
        throwOnCommand?.let { throw it }
        if (playPauseResult.isSuccess) {
            currentSnapshot = currentSnapshot.copy(
                playbackState = if (currentSnapshot.playbackState == PlaybackState.PLAYING) {
                    PlaybackState.PAUSED
                } else {
                    PlaybackState.PLAYING
                },
            )
        }
        return playPauseResult
    }

    override fun changeVolume(deltaPercent: Int): Result<Unit> {
        volumeCalls++
        volumeDeltas += deltaPercent
        throwOnCommand?.let { throw it }
        if (volumeResult.isSuccess) {
            currentSnapshot = currentSnapshot.copy(
                volumePercent = Clamp.volumePercent(currentSnapshot.volumePercent + deltaPercent),
            )
        }
        return volumeResult
    }

    override fun toggleMute(): Result<Unit> {
        muteCalls++
        throwOnCommand?.let { throw it }
        if (muteResult.isSuccess) {
            currentSnapshot = currentSnapshot.copy(muted = !currentSnapshot.muted)
        }
        return muteResult
    }

    override fun seek(deltaSeconds: Int): Result<Unit> {
        seekCalls++
        seekDeltas += deltaSeconds
        throwOnCommand?.let { throw it }
        if (seekResult.isSuccess) {
            currentSnapshot = currentSnapshot.copy(
                positionSeconds = (currentSnapshot.positionSeconds + deltaSeconds)
                    .coerceIn(0L, currentSnapshot.durationSeconds),
            )
        }
        return seekResult
    }

    override fun snapshot(): CastSnapshot {
        snapshotCalls++
        throwOnSnapshot?.let { throw it }
        return currentSnapshot
    }

    override fun devices(): List<String> {
        devicesCalls++
        throwOnDevices?.let { throw it }
        return discoveredDevices
    }

    override fun selectDevice(index: Int): Result<Unit> {
        selectDeviceCalls++
        selectedIndices += index
        throwOnCommand?.let { throw it }
        if (selectDeviceResult.isSuccess) {
            // §13.3 rule 6: the new session is empty. Nothing carries over but the device name.
            currentSnapshot = currentSnapshot.copy(
                connected = true,
                deviceName = discoveredDevices.getOrElse(index) { "" },
                playbackState = PlaybackState.UNKNOWN,
                title = "",
                positionSeconds = 0L,
                durationSeconds = 0L,
            )
        }
        return selectDeviceResult
    }
}
