package com.example.pebblecast.protocol

/**
 * The only verbs that actually touch Google's Cast SDK (protocol.md §11).
 *
 * `CastController` in the app module implements this against `CastSession` /
 * `RemoteMediaClient` and contains no branching worth testing on a device; everything
 * interesting — version check, dedup, dispatch, error mapping — lives in [CommandRouter] and is
 * tested here with a fake.
 *
 * Implementations should report failure as [Result.failure] rather than by throwing, but
 * [CommandRouter] tolerates a throw from any of these methods.
 */
interface CastCommands {
    fun togglePlayPause(): Result<Unit>
    fun changeVolume(deltaPercent: Int): Result<Unit>
    fun toggleMute(): Result<Unit>

    /**
     * Relative seek in seconds; [deltaSeconds] arrives already clamped to `[-300, +300]` (§3).
     *
     * Where that lands is the implementation's business, because only it can see the duration:
     * it saturates the resulting position into `[0, duration]` rather than rejecting an
     * overshoot, and fails with a short reason on live or unknown-length media
     * (`duration_seconds == 0`), which cannot be seeked (§3).
     */
    fun seek(deltaSeconds: Int): Result<Unit>

    fun snapshot(): CastSnapshot
}

/**
 * Pure. Decides what a watch message means and what to send back (protocol.md §11).
 *
 * [handle] never throws: a malformed dictionary, a version mismatch, an unknown command and a
 * Cast failure are all *answered*, because the watch must never be left on a dead screen
 * (§6.6, §6.7). Every reply carries every phone → watch key (§6.4).
 *
 * Not thread-safe: it holds a [RequestDeduplicator]. The app module serialises command handling
 * so that two volume changes cannot race (README_ARCH.md §8).
 */
class CommandRouter(
    private val commands: CastCommands,
    private val deduplicator: RequestDeduplicator = RequestDeduplicator(),
) {

    /** The phone → watch fields to send in reply to one watch message. */
    fun handle(fields: Map<Int, Any?>): Map<Int, Any> =
        when (val decoded = CommandCodec.decode(fields)) {
            // §11.1 — an unreadable message still gets an answer, correlated with its request
            // ID if that much survived.
            is DecodeResult.Invalid -> errorReply(
                errorCode = decoded.errorCode,
                errorText = decoded.reason,
                requestId = CommandCodec.bestEffortRequestId(fields),
            )

            is DecodeResult.Ok -> route(decoded.message)
        }

    private fun route(message: CommandMessage): Map<Int, Any> {
        // §11.2 — terminal for the command, not for the link: still a full STATUS.
        if (message.version != Protocol.VERSION) {
            return errorReply(
                Protocol.ERROR_VERSION_MISMATCH,
                TEXT_VERSION_MISMATCH,
                message.requestId,
            )
        }

        // §11.3 — GET_STATUS is idempotent: no dedup, no side effect, no error.
        if (message.command == Protocol.CMD_GET_STATUS) {
            return statusReply(message.requestId)
        }

        // §11.4 / §6.2 — a retried state-changing command is answered with the current state and
        // nothing else happens. The volume must not move twice.
        if (!deduplicator.shouldApply(message.requestId)) {
            return statusReply(message.requestId)
        }

        // §11.5. An unknown code is rejected BEFORE markApplied: nothing was applied, so there is
        // nothing to remember, and a revision that implements that code will still honour a retry
        // of the same request ID.
        //
        // Seeking is dispatched like any other state-changing verb. The router clamps the delta
        // (§3) and stops there: saturating the resulting position into [0, duration] and refusing
        // live media both need a duration, which is on the far side of this seam.
        val outcome: Result<Unit> = when (message.command) {
            Protocol.CMD_TOGGLE_PLAY_PAUSE -> attempt { commands.togglePlayPause() }

            Protocol.CMD_VOLUME_DELTA ->
                attempt { commands.changeVolume(Clamp.volumeDelta(message.argument)) }

            Protocol.CMD_TOGGLE_MUTE -> attempt { commands.toggleMute() }

            Protocol.CMD_SEEK_DELTA ->
                attempt { commands.seek(Clamp.seekDelta(message.argument)) }

            else ->
                return errorReply(Protocol.ERROR_UNSUPPORTED, TEXT_UNSUPPORTED, message.requestId)
        }

        // The command was dispatched, so the request ID is spent either way: a retry of it must
        // not fire a second delta at the receiver (§6.2). The watch increments its request ID
        // for every fresh press, so a genuine retry is the only thing this suppresses.
        deduplicator.markApplied(message.requestId)

        val failure = outcome.exceptionOrNull() ?: return statusReply(message.requestId)
        return errorReply(
            Protocol.ERROR_COMMAND_FAILED,
            failure.message?.takeIf { it.isNotBlank() } ?: TEXT_COMMAND_FAILED,
            message.requestId,
        )
    }

    /** A complete STATUS for the current state (§6.4). */
    private fun statusReply(requestId: Long): Map<Int, Any> =
        StatusCodec.encode(bestEffortSnapshot(), requestId)

    /**
     * §11.1 / §11.6 — the error fields overlaid on a complete snapshot, so the reply carries
     * every phone → watch key and the watch is never left without a way back.
     */
    private fun errorReply(errorCode: Int, errorText: String, requestId: Long): Map<Int, Any> =
        StatusCodec.encode(bestEffortSnapshot(), requestId) +
            StatusCodec.encodeError(errorCode, errorText, requestId)

    /**
     * `snapshot()` reaches into the Cast SDK and may throw. [handle] must not, so a throw
     * degrades to a disconnected snapshot that says the phone could not read its own state
     * rather than to a crash in a bound service.
     */
    private fun bestEffortSnapshot(): CastSnapshot =
        runCatching { commands.snapshot() }.getOrDefault(UNREADABLE_SNAPSHOT)

    /** Flattens a throw out of a [CastCommands] method into the [Result] it should have been. */
    private fun attempt(block: () -> Result<Unit>): Result<Unit> =
        runCatching { block() }.getOrElse { Result.failure(it) }

    private companion object {
        const val TEXT_VERSION_MISMATCH = "Update phone/watch app"
        const val TEXT_UNSUPPORTED = "Unsupported command"
        const val TEXT_COMMAND_FAILED = "Command failed"

        val UNREADABLE_SNAPSHOT = CastSnapshot(
            connected = false,
            deviceName = "",
            playbackState = PlaybackState.UNKNOWN,
            volumePercent = 0,
            muted = false,
            title = "",
            positionSeconds = 0L,
            durationSeconds = 0L,
            errorCode = Protocol.ERROR_COMMAND_FAILED,
            errorText = "Status unavailable",
        )
    }
}
