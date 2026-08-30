package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The `handle` contract of protocol.md §11, in the order the document states it:
 * decode, version, GET_STATUS, dedup, dispatch/error mapping, and a complete STATUS every time.
 */
class CommandRouterTest {

    private val cast = FakeCastCommands()
    private val router = CommandRouter(cast)

    private fun errorCodeOf(reply: Map<Int, Any>): Int = reply[Protocol.KEY_ERROR_CODE] as Int

    private fun assertCompleteStatus(reply: Map<Int, Any>) {
        assertEquals(COMPLETE_STATUS_KEYS, reply.keys, "every phone to watch key must be present")
        assertEquals(Protocol.VERSION, reply[Protocol.KEY_PROTOCOL_VERSION])
    }

    // ---- §11.1 decode ------------------------------------------------------------------

    @Test
    fun `a malformed message is answered with ERROR_MALFORMED and a full status`() {
        val reply = router.handle(commandFields(Protocol.CMD_VOLUME_DELTA) - Protocol.KEY_COMMAND)

        assertEquals(Protocol.ERROR_MALFORMED, errorCodeOf(reply))
        assertEquals(Protocol.MSG_ERROR, reply[Protocol.KEY_MESSAGE_TYPE])
        assertCompleteStatus(reply)
        assertEquals(0, cast.totalCommandCalls, "nothing may be dispatched from a bad message")
    }

    @Test
    fun `a wrong-typed key is answered with ERROR_MALFORMED`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA) + (Protocol.KEY_ARGUMENT to "louder")

        val reply = router.handle(fields)

        assertEquals(Protocol.ERROR_MALFORMED, errorCodeOf(reply))
        assertCompleteStatus(reply)
        assertEquals(0, cast.volumeCalls)
    }

    @Test
    fun `a malformed reply still correlates with the request id when one survived`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 12) - Protocol.KEY_COMMAND
        assertEquals(12L, router.handle(fields)[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `an unreadable request id replies as unsolicited rather than throwing`() {
        val reply = router.handle(mapOf(Protocol.KEY_REQUEST_ID to "nonsense"))

        assertEquals(0L, reply[Protocol.KEY_REQUEST_ID])
        assertEquals(Protocol.ERROR_MALFORMED, errorCodeOf(reply))
        assertCompleteStatus(reply)
    }

    // ---- §11.2 version -----------------------------------------------------------------

    @Test
    fun `a version mismatch is answered with ERROR_VERSION_MISMATCH and a full status`() {
        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, version = 2))

        assertEquals(Protocol.ERROR_VERSION_MISMATCH, errorCodeOf(reply))
        assertCompleteStatus(reply)
        assertTrue((reply[Protocol.KEY_ERROR_TEXT] as String).isNotBlank(), "the watch needs words")
        assertEquals(0, cast.totalCommandCalls, "a mismatched version must not reach the SDK")
    }

    @Test
    fun `a version mismatch keeps the rest of the snapshot visible`() {
        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, version = 99))

        assertEquals("Living Room TV", reply[Protocol.KEY_DEVICE_NAME])
        assertEquals(40, reply[Protocol.KEY_VOLUME_PERCENT])
        assertEquals(Protocol.ERROR_VERSION_MISMATCH, errorCodeOf(reply))
    }

    // ---- §11.3 GET_STATUS --------------------------------------------------------------

    @Test
    fun `GET_STATUS is answered with a clean status and no side effect`() {
        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 1))

        assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
        assertCompleteStatus(reply)
        assertEquals(0, cast.totalCommandCalls)
    }

    @Test
    fun `GET_STATUS is exempt from dedup and answered every time`() {
        val first = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 5))
        val second = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 5))
        val third = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 5))

        for (reply in listOf(first, second, third)) {
            assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
            assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply), "a repeat is not an error")
            assertCompleteStatus(reply)
        }
    }

    @Test
    fun `GET_STATUS is answered even reusing the id of a command that was applied`() {
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 5, argument = 5))

        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 5))

        assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
        assertEquals(45, reply[Protocol.KEY_VOLUME_PERCENT])
        assertEquals(1, cast.volumeCalls)
    }

    // ---- §11.4 dedup -------------------------------------------------------------------

    /** protocol.md §6.2: "a retried CMD_VOLUME_DELTA must not move volume twice". */
    @Test
    fun `a repeated request id applies no second volume change`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 9, argument = 5)

        val first = router.handle(fields)
        val second = router.handle(fields)

        assertEquals(1, cast.volumeCalls, "the retry must not reach the Cast SDK")
        assertEquals(listOf(5), cast.volumeDeltas)
        assertEquals(45, first[Protocol.KEY_VOLUME_PERCENT], "40 + 5")
        assertEquals(45, second[Protocol.KEY_VOLUME_PERCENT], "and not 50")

        // The retry is still answered, and answered cleanly: a suppressed duplicate is not an
        // error, it is just a fresh snapshot (§11.4).
        assertEquals(Protocol.MSG_STATUS, second[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(second))
        assertCompleteStatus(second)
    }

    @Test
    fun `a repeated request id suppresses play pause, mute and seek too`() {
        router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 2))
        router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 2))
        router.handle(commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 3))
        router.handle(commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 3))
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 4, argument = 30))
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 4, argument = 30))

        assertEquals(1, cast.playPauseCalls)
        assertEquals(1, cast.muteCalls)
        assertEquals(1, cast.seekCalls)
    }

    @Test
    fun `a new request id applies again`() {
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 5))
        val reply = router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 2, argument = 5))

        assertEquals(2, cast.volumeCalls)
        assertEquals(listOf(5, 5), cast.volumeDeltas)
        assertEquals(50, reply[Protocol.KEY_VOLUME_PERCENT], "40 + 5 + 5")
    }

    @Test
    fun `a request id evicted from the dedup window applies again`() {
        // The window is 8 deep (§6.2). Nine newer commands push id 1 out of it.
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 1))
        for (id in 2..10) {
            router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = id, argument = 1))
        }

        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 1))

        assertEquals(11, cast.volumeCalls, "10 fresh ids plus the re-applied evicted one")
    }

    // ---- §11.5 dispatch and error mapping ------------------------------------------------

    @Test
    fun `toggle play pause is dispatched and confirmed by the reply`() {
        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 1))

        assertEquals(1, cast.playPauseCalls)
        assertEquals(PlaybackState.PAUSED.code, reply[Protocol.KEY_PLAYBACK_STATE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
        assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
    }

    @Test
    fun `toggle mute is dispatched and confirmed by the reply`() {
        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 1))

        assertEquals(1, cast.muteCalls)
        assertEquals(1, reply[Protocol.KEY_MUTED])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
    }

    @Test
    fun `the volume delta is clamped to plus or minus twenty before it reaches the SDK`() {
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 500))
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 2, argument = -500))
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 3, argument = 5))

        assertEquals(listOf(20, -20, 5), cast.volumeDeltas)
    }

    @Test
    fun `a volume delta with no argument is a zero delta, not a failure`() {
        val reply = router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1))

        assertEquals(listOf(0), cast.volumeDeltas)
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
        assertEquals(40, reply[Protocol.KEY_VOLUME_PERCENT])
    }

    @Test
    fun `an unknown command is answered with ERROR_UNSUPPORTED`() {
        val reply = router.handle(commandFields(command = 99, requestId = 1))

        assertEquals(Protocol.ERROR_UNSUPPORTED, errorCodeOf(reply))
        assertCompleteStatus(reply)
        assertEquals(0, cast.totalCommandCalls, "an unknown code must never be guessed at")
    }

    @Test
    fun `an unsupported command does not consume its request id`() {
        // Nothing was applied, so nothing is remembered: a retry of the same id must still be
        // able to take effect once that code means something.
        router.handle(commandFields(command = 99, requestId = 4, argument = 30))

        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 4, argument = 5))

        assertEquals(1, cast.volumeCalls)
    }

    // ---- §11.5 seek: dispatched like any other state-changing command ---------------------

    /**
     * protocol.md §10 "Seek delta clamped to +/-300". Where the seek *lands* — saturating into
     * `[0, duration]`, refusing live media — is the CastCommands implementation's job (§3): the
     * router cannot see a duration, so it clamps the delta and hands it over.
     */
    @Test
    fun `the seek delta is clamped to plus or minus three hundred before it reaches the SDK`() {
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1, argument = 100_000))
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 2, argument = -100_000))
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 3, argument = 30))
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 4, argument = -30))

        assertEquals(listOf(300, -300, 30, -30), cast.seekDeltas)
    }

    @Test
    fun `a seek is dispatched and answered with a clean complete status`() {
        val reply = router.handle(
            commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1, argument = 30),
        )

        assertEquals(1, cast.seekCalls)
        assertEquals(listOf(30), cast.seekDeltas)
        assertEquals(Protocol.MSG_STATUS, reply[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
        assertEquals(42L, reply[Protocol.KEY_POSITION_SECONDS], "12 + 30, as the fake moved it")
        assertCompleteStatus(reply)
    }

    @Test
    fun `a seek with no argument is a zero delta, not a failure`() {
        val reply = router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1))

        assertEquals(listOf(0), cast.seekDeltas)
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply))
    }

    /** protocol.md §10: "Seek participates in duplicate suppression" (§3, §6.2). */
    @Test
    fun `a repeated request id applies no second seek`() {
        val fields = commandFields(Protocol.CMD_SEEK_DELTA, requestId = 9, argument = 30)

        val first = router.handle(fields)
        val second = router.handle(fields)

        assertEquals(1, cast.seekCalls, "the retry must not reach the Cast SDK")
        assertEquals(listOf(30), cast.seekDeltas)
        assertEquals(42L, first[Protocol.KEY_POSITION_SECONDS], "12 + 30")
        assertEquals(42L, second[Protocol.KEY_POSITION_SECONDS], "and not 72")

        // A suppressed duplicate is not an error, just a fresh snapshot (§11.4).
        assertEquals(Protocol.MSG_STATUS, second[Protocol.KEY_MESSAGE_TYPE])
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(second))
        assertCompleteStatus(second)
    }

    @Test
    fun `a new request id seeks again`() {
        router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1, argument = 30))
        val reply = router.handle(commandFields(Protocol.CMD_SEEK_DELTA, requestId = 2, argument = 30))

        assertEquals(2, cast.seekCalls)
        assertEquals(listOf(30, 30), cast.seekDeltas)
        assertEquals(72L, reply[Protocol.KEY_POSITION_SECONDS], "12 + 30 + 30")
    }

    /**
     * The live-media refusal of §3 is the implementation's, but its failure has to survive the
     * seam: whatever reason it gives reaches the watch as ERROR_COMMAND_FAILED, not
     * ERROR_UNSUPPORTED.
     */
    @Test
    fun `a failed seek is answered with ERROR_COMMAND_FAILED and its message`() {
        cast.seekResult = Result.failure(IllegalStateException("Live stream"))

        val reply = router.handle(
            commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1, argument = 30),
        )

        assertEquals(1, cast.seekCalls)
        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertEquals("Live stream", reply[Protocol.KEY_ERROR_TEXT])
        assertCompleteStatus(reply)
    }

    @Test
    fun `a seek that throws is mapped to ERROR_COMMAND_FAILED, not propagated`() {
        cast.throwOnCommand = IllegalStateException("SDK exploded")

        val reply = router.handle(
            commandFields(Protocol.CMD_SEEK_DELTA, requestId = 1, argument = 30),
        )

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertCompleteStatus(reply)
    }

    @Test
    fun `a failed seek still consumes its request id, so a retry cannot double-apply`() {
        cast.seekResult = Result.failure(IllegalStateException("Live stream"))
        val fields = commandFields(Protocol.CMD_SEEK_DELTA, requestId = 6, argument = 30)

        router.handle(fields)
        router.handle(fields)

        assertEquals(1, cast.seekCalls)
    }

    @Test
    fun `a failed command is answered with ERROR_COMMAND_FAILED and its message`() {
        cast.volumeResult = Result.failure(IllegalStateException("No Cast session"))

        val reply = router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 5))

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertEquals("No Cast session", reply[Protocol.KEY_ERROR_TEXT])
        assertCompleteStatus(reply)
    }

    @Test
    fun `a failure with no message still says something`() {
        cast.playPauseResult = Result.failure(RuntimeException())

        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 1))

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertTrue((reply[Protocol.KEY_ERROR_TEXT] as String).isNotBlank())
    }

    @Test
    fun `a command that throws is mapped to ERROR_COMMAND_FAILED, not propagated`() {
        cast.throwOnCommand = IllegalStateException("SDK exploded")

        // handle never throws (§11): a propagated exception would fail this test outright.
        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 1))

        assertEquals(Protocol.ERROR_COMMAND_FAILED, errorCodeOf(reply))
        assertCompleteStatus(reply)
    }

    @Test
    fun `a failed command still consumes its request id, so a retry cannot double-apply`() {
        cast.volumeResult = Result.failure(IllegalStateException("No Cast session"))
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 6, argument = 5)

        router.handle(fields)
        router.handle(fields)

        assertEquals(1, cast.volumeCalls)
    }

    @Test
    fun `an error text longer than the watch buffer is truncated`() {
        cast.muteResult = Result.failure(IllegalStateException("z".repeat(300)))

        val reply = router.handle(commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 1))

        val text = reply[Protocol.KEY_ERROR_TEXT] as String
        assertEquals(Protocol.ERROR_TEXT_MAX_BYTES - 1, text.utf8Size())
    }

    // ---- §11.6 every reply is a complete STATUS -----------------------------------------

    @Test
    fun `every reply carries every phone to watch key`() {
        val inputs: List<Map<Int, Any?>> = listOf(
            emptyMap(),
            mapOf(1 to 2, 3 to 4),
            mapOf(Protocol.KEY_PROTOCOL_VERSION to "one"),
            commandFields(Protocol.CMD_GET_STATUS, requestId = 1),
            commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 2),
            commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 3, argument = 5),
            commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 3, argument = 5), // a retry
            commandFields(Protocol.CMD_TOGGLE_MUTE, requestId = 4),
            commandFields(Protocol.CMD_SEEK_DELTA, requestId = 5, argument = 30),
            commandFields(Protocol.CMD_SEEK_DELTA, requestId = 5, argument = 30), // a retry
            commandFields(command = 200, requestId = 6),
            commandFields(Protocol.CMD_GET_STATUS, requestId = 7, version = 42),
            commandFields(Protocol.CMD_GET_STATUS, requestId = 8) - Protocol.KEY_REQUEST_ID,
        )

        for (input in inputs) {
            // handle never throws, whatever arrives (§11); a throw here fails the test.
            val reply = router.handle(input)
            assertEquals(COMPLETE_STATUS_KEYS, reply.keys, "incomplete reply for $input")
            assertEquals(Protocol.VERSION, reply[Protocol.KEY_PROTOCOL_VERSION])
            assertTrue(
                reply[Protocol.KEY_MESSAGE_TYPE] == Protocol.MSG_STATUS ||
                    reply[Protocol.KEY_MESSAGE_TYPE] == Protocol.MSG_ERROR,
                "a reply is a STATUS or an ERROR carrying one, for $input",
            )
        }
    }

    @Test
    fun `a reply echoes the request id it answers`() {
        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 4_000))
        assertEquals(4_000L, reply[Protocol.KEY_REQUEST_ID])
    }

    @Test
    fun `the reply is a fresh snapshot taken after the command ran`() {
        val before = cast.snapshotCalls

        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 1, argument = 5))

        assertTrue(cast.snapshotCalls > before, "the router must re-read the state it reports")
        assertEquals(45, cast.currentSnapshot.volumePercent)
    }

    @Test
    fun `a snapshot that throws degrades to a complete disconnected status`() {
        cast.throwOnSnapshot = IllegalStateException("Cast context unavailable")

        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 1))

        assertCompleteStatus(reply)
        assertEquals(0, reply[Protocol.KEY_CAST_CONNECTED])
        assertEquals(PlaybackState.UNKNOWN.code, reply[Protocol.KEY_PLAYBACK_STATE])
    }

    @Test
    fun `a standing snapshot error is reported when the command itself succeeded`() {
        cast.currentSnapshot = sampleSnapshot(
            connected = true,
            errorCode = Protocol.ERROR_NO_MEDIA,
            errorText = "Nothing loaded",
        )

        val reply = router.handle(commandFields(Protocol.CMD_GET_STATUS, requestId = 1))

        assertEquals(Protocol.ERROR_NO_MEDIA, errorCodeOf(reply))
        assertEquals("Nothing loaded", reply[Protocol.KEY_ERROR_TEXT])
    }

    @Test
    fun `an injected deduplicator is used`() {
        val shared = RequestDeduplicator(capacity = 1)
        val injectedCast = FakeCastCommands()
        val injectedRouter = CommandRouter(injectedCast, shared)
        shared.markApplied(77L)

        injectedRouter.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 77, argument = 5))

        assertEquals(
            0,
            injectedCast.volumeCalls,
            "the router must consult the deduplicator it was given",
        )
    }

    // ---- §12 album art ------------------------------------------------------------------

    private fun artRequestOf(fields: Map<Int, Any?>): ArtRequest =
        requireNotNull(router.handleMessage(fields).artRequest) { "expected an art request" }

    @Test
    fun `a get art command is surfaced to the caller instead of being served here`() {
        // The router must not fetch the image: that needs the Cast metadata and an HTTP client,
        // both of which live in the app module (§12.1 step 4).
        val request = artRequestOf(
            artCommandFields(maxEdge = 48, format = Protocol.ART_FORMAT_BW_1BIT, token = 31L, requestId = 5)
        )

        assertEquals(5L, request.requestId)
        assertEquals(31L, request.token)
        assertEquals(48, request.maxEdge)
        assertEquals(Protocol.ART_FORMAT_BW_1BIT, request.format)
    }

    @Test
    fun `a get art command is answered with a complete status and no error`() {
        val reply = router.handleMessage(artCommandFields())

        assertCompleteStatus(reply.fields)
        assertEquals(Protocol.ERROR_NONE, errorCodeOf(reply.fields))
        assertEquals(Protocol.MSG_STATUS, reply.fields[Protocol.KEY_MESSAGE_TYPE])
    }

    @Test
    fun `a get art command reaches none of the Cast verbs`() {
        router.handleMessage(artCommandFields())
        assertEquals(0, cast.totalCommandCalls, "art is not a state change")
    }

    @Test
    fun `the requested edge is clamped to ART_MAX_EDGE`() {
        assertEquals(Protocol.ART_MAX_EDGE, artRequestOf(artCommandFields(maxEdge = 240)).maxEdge)
        assertEquals(Protocol.ART_MAX_EDGE, artRequestOf(artCommandFields(maxEdge = null)).maxEdge)
        assertEquals(20, artRequestOf(artCommandFields(maxEdge = 20)).maxEdge)
    }

    @Test
    fun `a repeated get art request id is answered again, not suppressed`() {
        // §12.3 - GET_ART is idempotent like GET_STATUS. Suppressing a retry would leave a watch
        // whose transfer died mid-run waiting forever for chunks that never come.
        val first = router.handleMessage(artCommandFields(requestId = 12))
        val retry = router.handleMessage(artCommandFields(requestId = 12))

        assertEquals(first.artRequest, retry.artRequest)
        assertEquals(12L, requireNotNull(retry.artRequest).requestId)
        assertCompleteStatus(retry.fields)
    }

    @Test
    fun `a get art request does not spend a request id for the commands that do dedup`() {
        // The art request must not mark its ID applied, or a state-changing command that happened
        // to reuse it would be swallowed.
        router.handleMessage(artCommandFields(requestId = 3))
        router.handle(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 3, argument = 5))

        assertEquals(1, cast.volumeCalls)
        assertEquals(listOf(5), cast.volumeDeltas)
    }

    @Test
    fun `a get art asking for a format this revision cannot render is unsupported`() {
        // §12.2 - the phone renders whatever the watch asked for, but only formats that exist.
        val reply = router.handleMessage(artCommandFields(format = 3))

        assertEquals(Protocol.ERROR_UNSUPPORTED, errorCodeOf(reply.fields))
        assertCompleteStatus(reply.fields)
        assertNull(reply.artRequest, "nothing renderable was asked for")
    }

    @Test
    fun `a get art with no format at all is unsupported rather than guessed`() {
        val reply = router.handleMessage(artCommandFields(format = null))

        assertEquals(Protocol.ERROR_UNSUPPORTED, errorCodeOf(reply.fields))
        assertNull(reply.artRequest)
    }

    @Test
    fun `a version mismatch on a get art starts no transfer`() {
        val reply = router.handleMessage(artCommandFields(version = 2))

        assertEquals(Protocol.ERROR_VERSION_MISMATCH, errorCodeOf(reply.fields))
        assertNull(reply.artRequest)
    }

    @Test
    fun `no other command produces an art request`() {
        for (command in listOf(
            Protocol.CMD_GET_STATUS,
            Protocol.CMD_TOGGLE_PLAY_PAUSE,
            Protocol.CMD_VOLUME_DELTA,
            Protocol.CMD_TOGGLE_MUTE,
            Protocol.CMD_SEEK_DELTA,
            99,
        )) {
            val reply = router.handleMessage(commandFields(command, requestId = command + 100))
            assertNull(reply.artRequest, "command $command must not start a transfer")
        }
    }

    @Test
    fun `handle returns exactly the fields handleMessage carries`() {
        // The pre-album-art entry point still works and still answers everything.
        val fields = artCommandFields(requestId = 7)
        assertEquals(router.handleMessage(fields).fields, router.handle(fields))
    }

    @Test
    fun `every reply carries the snapshot's artwork token`() {
        cast.currentSnapshot = sampleSnapshot(artToken = 555L)

        assertEquals(555L, router.handle(commandFields(Protocol.CMD_GET_STATUS))[Protocol.KEY_ART_TOKEN])
        assertEquals(555L, router.handle(artCommandFields())[Protocol.KEY_ART_TOKEN])
        assertEquals(
            555L,
            router.handle(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 2))[Protocol.KEY_ART_TOKEN],
        )
    }
}
