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

    /**
     * Cast devices discovered right now, in a stable order (§13).
     *
     * May be empty while discovery warms up and may grow or shrink between two calls — the
     * implementation runs an active scan only while the watch is asking (§13.3 rule 5), so this
     * is a live view, not a cached list. The router sends the size with every entry so the watch
     * can notice it moving.
     */
    fun devices(): List<String>

    /**
     * Starts a session on `devices()[index]` (§13.3).
     *
     * The index is validated against the live list by the router before this is called, but the
     * list can still shrink in between; an implementation that finds the index gone reports
     * [Result.failure] rather than selecting the wrong device.
     *
     * Selecting does not move what is playing (§13.3 rule 6): the old session ends and a new,
     * empty one starts.
     */
    fun selectDevice(index: Int): Result<Unit>
}

/**
 * A `CMD_GET_ART` the router decoded and validated but deliberately did not act on
 * (protocol.md §12.1).
 *
 * Fetching the image needs the Cast SDK's media metadata and an HTTP client, both of which live
 * in the app module, so the router surfaces the request instead of serving it: it answers the
 * watch with a STATUS (§6.4 — every reply is a complete snapshot) and hands the caller this,
 * which is everything the encoder needs. The app then loads the artwork for [token], calls
 * [ArtCodec.encode] with [maxEdge] and [format], and sends [ArtCodec.chunk]'s messages — or
 * sends nothing at all, because artwork is decorative and a failed transfer is never an error
 * the user sees (§12.3).
 *
 * [maxEdge] is already clamped to `1..`[Protocol.ART_MAX_EDGE] (§12.3) and [format] is already
 * known to be one this revision defines, so the app module has no protocol decisions left.
 * [requestId] is the request the chunks correlate with.
 */
data class ArtRequest(
    val requestId: Long,
    val token: Long,
    val maxEdge: Int,
    val format: Int,
)

/**
 * One reply: the fields to send now, and — for `CMD_GET_ART` — the art transfer the caller
 * should start afterwards.
 *
 * [fields] is always a complete STATUS (§6.4). [artRequest] is null for every message except a
 * well-formed `CMD_GET_ART`.
 */
data class RouterReply(
    val fields: Map<Int, Any>,
    val artRequest: ArtRequest? = null,
)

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

    /**
     * The phone → watch fields to send in reply to one watch message.
     *
     * The original §11 contract, unchanged. A caller that supports album art uses
     * [handleMessage] instead, which returns the same fields plus the [ArtRequest] a
     * `CMD_GET_ART` produced; through this entry point an art request is answered with a STATUS
     * and no transfer is started.
     */
    fun handle(fields: Map<Int, Any?>): Map<Int, Any> = handleMessage(fields).fields

    /** [handle], plus whatever the message asks the caller to do next (§12.1). */
    fun handleMessage(fields: Map<Int, Any?>): RouterReply =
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

    private fun route(message: CommandMessage): RouterReply {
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

        // §12.3 — GET_ART is idempotent too and is NOT duplicate-suppressed: a transfer that died
        // half way through is retried with the same request ID, and suppressing that would leave
        // the watch waiting forever for chunks that never come. It is handled before the
        // deduplicator for exactly that reason, and it never reaches markApplied.
        if (message.command == Protocol.CMD_GET_ART) {
            return artReply(message)
        }

        // §13.3 rule 2 — LIST_DEVICES changes nothing and is exempt from duplicate suppression
        // for the same reason as GET_ART: the watch walks the list one index at a time and a
        // retried entry has to be answered, not swallowed. Like GET_ART it never reaches
        // markApplied.
        if (message.command == Protocol.CMD_LIST_DEVICES) {
            return deviceListReply(message)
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

            // §13.3 rule 3 — state-changing, so it is deduplicated like every other verb here:
            // a retried select must not tear the session down and rebuild it a second time.
            // Range is checked against the live list rather than clamped, because an index that
            // has gone out of range means the device is gone, and silently selecting a
            // neighbouring device would be worse than saying so (§13.3 rule 4).
            Protocol.CMD_SELECT_DEVICE -> {
                val count = liveDeviceCount()
                if (message.argument < 0 || message.argument >= count) {
                    deduplicator.markApplied(message.requestId)
                    return RouterReply(
                        errorReply(
                            Protocol.ERROR_COMMAND_FAILED,
                            TEXT_NO_SUCH_DEVICE,
                            message.requestId,
                        ).fields + StatusCodec.encodeDeviceCount(count)
                    )
                }
                attempt { commands.selectDevice(message.argument) }
            }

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

    /**
     * §12.1 step 3–4. The reply is a STATUS — the watch's state is never left stale by an art
     * request — and the transfer itself is handed back to the caller as an [ArtRequest].
     *
     * The one decision made here is the format: the phone renders whatever the watch asked for
     * (§12.2), but a format this revision does not define is nothing it can render, so it is
     * answered [Protocol.ERROR_UNSUPPORTED] like any other unknown code (§3) and no transfer is
     * started. The requested edge, by contrast, is clamped rather than refused (§12.3).
     */
    private fun artReply(message: CommandMessage): RouterReply {
        if (message.artFormat != Protocol.ART_FORMAT_COLOR_8BIT &&
            message.artFormat != Protocol.ART_FORMAT_BW_1BIT
        ) {
            return errorReply(Protocol.ERROR_UNSUPPORTED, TEXT_ART_FORMAT, message.requestId)
        }

        return RouterReply(
            fields = StatusCodec.encode(bestEffortSnapshot(), message.requestId),
            artRequest = ArtRequest(
                requestId = message.requestId,
                token = message.artToken,
                maxEdge = ArtCodec.clampEdge(message.argument),
                format = message.artFormat,
            ),
        )
    }

    /**
     * §13.1 — one entry of the device list, carried on an ordinary STATUS (§13.2).
     *
     * The count travels on both paths. On the success path it lets the watch size its list; on
     * the failure path it is the only way the watch learns the list shrank under it, which is
     * exactly what happens when a device drops off the network between the watch reading a count
     * and walking to that index (§13.3 rule 7).
     */
    private fun deviceListReply(message: CommandMessage): RouterReply {
        val devices = runCatching { commands.devices() }.getOrDefault(emptyList())
        val count = devices.size.coerceAtMost(Protocol.DEVICE_LIST_MAX)

        if (message.argument < 0 || message.argument >= count) {
            return RouterReply(
                errorReply(
                    Protocol.ERROR_COMMAND_FAILED,
                    TEXT_NO_SUCH_DEVICE,
                    message.requestId,
                ).fields + StatusCodec.encodeDeviceCount(count)
            )
        }

        return RouterReply(
            StatusCodec.encode(bestEffortSnapshot(), message.requestId) +
                StatusCodec.encodeDeviceEntry(
                    index = message.argument,
                    name = devices[message.argument],
                    count = count,
                )
        )
    }

    /** The live device count, capped, and 0 if the Cast SDK threw reaching for it. */
    private fun liveDeviceCount(): Int =
        runCatching { commands.devices().size }.getOrDefault(0)
            .coerceAtMost(Protocol.DEVICE_LIST_MAX)

    /** A complete STATUS for the current state (§6.4). */
    private fun statusReply(requestId: Long): RouterReply =
        RouterReply(StatusCodec.encode(bestEffortSnapshot(), requestId))

    /**
     * §11.1 / §11.6 — the error fields overlaid on a complete snapshot, so the reply carries
     * every phone → watch key and the watch is never left without a way back.
     */
    private fun errorReply(errorCode: Int, errorText: String, requestId: Long): RouterReply =
        RouterReply(
            StatusCodec.encode(bestEffortSnapshot(), requestId) +
                StatusCodec.encodeError(errorCode, errorText, requestId)
        )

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
        const val TEXT_ART_FORMAT = "Unsupported art format"
        const val TEXT_NO_SUCH_DEVICE = "No such device"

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
