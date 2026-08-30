package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * protocol.md §10, Kotlin column: missing key tolerated, wrong-typed key rejected as
 * ERROR_MALFORMED, unknown key ignored.
 */
class CommandCodecTest {

    private fun ok(fields: Map<Int, Any?>): CommandMessage =
        assertInstanceOf(DecodeResult.Ok::class.java, CommandCodec.decode(fields)).message

    private fun invalid(fields: Map<Int, Any?>): DecodeResult.Invalid =
        assertInstanceOf(DecodeResult.Invalid::class.java, CommandCodec.decode(fields))

    @Test
    fun `decodes a complete command`() {
        val message = ok(commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 7, argument = -5))

        assertEquals(Protocol.VERSION, message.version)
        assertEquals(7L, message.requestId)
        assertEquals(Protocol.CMD_VOLUME_DELTA, message.command)
        assertEquals(-5, message.argument)
    }

    // ---- Missing keys ------------------------------------------------------------------

    @Test
    fun `a missing optional ARGUMENT means zero`() {
        val message = ok(commandFields(Protocol.CMD_TOGGLE_PLAY_PAUSE, requestId = 3))
        assertEquals(0, message.argument)
    }

    @Test
    fun `a missing MESSAGE_TYPE is tolerated`() {
        val message = ok(commandFields(Protocol.CMD_GET_STATUS, messageType = null))
        assertEquals(Protocol.CMD_GET_STATUS, message.command)
    }

    @Test
    fun `a missing PROTOCOL_VERSION is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) - Protocol.KEY_PROTOCOL_VERSION
        val result = invalid(fields)
        assertEquals(Protocol.ERROR_MALFORMED, result.errorCode)
        assertTrue(result.reason.isNotBlank())
    }

    @Test
    fun `a missing REQUEST_ID is malformed`() {
        val result = invalid(commandFields(Protocol.CMD_GET_STATUS) - Protocol.KEY_REQUEST_ID)
        assertEquals(Protocol.ERROR_MALFORMED, result.errorCode)
    }

    @Test
    fun `a missing COMMAND is malformed`() {
        val result = invalid(commandFields(Protocol.CMD_GET_STATUS) - Protocol.KEY_COMMAND)
        assertEquals(Protocol.ERROR_MALFORMED, result.errorCode)
    }

    @Test
    fun `an entirely empty dictionary is malformed, not a crash`() {
        assertEquals(Protocol.ERROR_MALFORMED, invalid(emptyMap()).errorCode)
    }

    @Test
    fun `an explicit null value counts as missing`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_COMMAND to null)
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `an explicitly null ARGUMENT means zero`() {
        val fields = commandFields(Protocol.CMD_TOGGLE_MUTE) + (Protocol.KEY_ARGUMENT to null)
        assertEquals(0, ok(fields).argument)
    }

    // ---- Wrong types -------------------------------------------------------------------

    @Test
    fun `a string where the version belongs is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_PROTOCOL_VERSION to "1")
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a string where the command belongs is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_COMMAND to "GET_STATUS")
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a string where the request id belongs is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_REQUEST_ID to "7")
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a wrong-typed ARGUMENT is malformed rather than silently zero`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA) + (Protocol.KEY_ARGUMENT to "+5")
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a floating point value is not an integer key`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA) + (Protocol.KEY_ARGUMENT to 5.0)
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a boolean is not an integer key`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_COMMAND to true)
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a byte array is not an integer key`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_REQUEST_ID to byteArrayOf(1))
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a phone-to-watch message type coming back from the watch is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS, messageType = Protocol.MSG_STATUS)
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    @Test
    fun `a wrong-typed MESSAGE_TYPE is malformed`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_MESSAGE_TYPE to "COMMAND")
        assertEquals(Protocol.ERROR_MALFORMED, invalid(fields).errorCode)
    }

    // ---- Unknown keys ------------------------------------------------------------------

    @Test
    fun `reserved and unknown keys are ignored`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA, requestId = 9, argument = 5) +
            mapOf(
                7 to "reserved range",
                18 to 1234,
                22 to byteArrayOf(0, 1, 2),
                255 to 3.5,
            )

        val message = ok(fields)

        assertEquals(9L, message.requestId)
        assertEquals(Protocol.CMD_VOLUME_DELTA, message.command)
        assertEquals(5, message.argument)
    }

    // ---- Widths and types the wire actually uses ---------------------------------------

    @Test
    fun `integral values arrive as Int, Long, Short or Byte`() {
        val fields = mapOf<Int, Any?>(
            Protocol.KEY_PROTOCOL_VERSION to 1.toByte(),
            Protocol.KEY_MESSAGE_TYPE to 1.toShort(),
            Protocol.KEY_REQUEST_ID to 11L,
            Protocol.KEY_COMMAND to Protocol.CMD_VOLUME_DELTA,
            Protocol.KEY_ARGUMENT to (-5).toShort(),
        )

        val message = ok(fields)

        assertEquals(1, message.version)
        assertEquals(11L, message.requestId)
        assertEquals(-5, message.argument)
    }

    @Test
    fun `a uint32 request id delivered as a negative Int is widened, not left negative`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_REQUEST_ID to -1)
        assertEquals(4_294_967_295L, ok(fields).requestId)
    }

    @Test
    fun `the largest uint32 request id survives`() {
        val fields = commandFields(Protocol.CMD_GET_STATUS) + (Protocol.KEY_REQUEST_ID to 4_294_967_295L)
        assertEquals(4_294_967_295L, ok(fields).requestId)
    }

    @Test
    fun `an oversized argument saturates instead of wrapping`() {
        val fields = commandFields(Protocol.CMD_VOLUME_DELTA) + (Protocol.KEY_ARGUMENT to Long.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, ok(fields).argument)

        val negative = commandFields(Protocol.CMD_VOLUME_DELTA) + (Protocol.KEY_ARGUMENT to Long.MIN_VALUE)
        assertEquals(Int.MIN_VALUE, ok(negative).argument)
    }

    // ---- Decisions that belong to the router, not to decoding ---------------------------

    @Test
    fun `a version mismatch decodes cleanly and is left for the router`() {
        val message = ok(commandFields(Protocol.CMD_TOGGLE_MUTE, version = 2))
        assertEquals(2, message.version)
    }

    @Test
    fun `an unknown command code decodes cleanly and is left for the router`() {
        val message = ok(commandFields(command = 99))
        assertEquals(99, message.command)
    }

    // ---- §12.1 CMD_GET_ART carries three values, not one --------------------------------

    @Test
    fun `a get art command decodes its edge, format and token`() {
        val message = ok(artCommandFields(maxEdge = 48, format = Protocol.ART_FORMAT_BW_1BIT, token = 9L))

        assertEquals(Protocol.CMD_GET_ART, message.command)
        assertEquals(48, message.argument, "ARGUMENT is the requested longest edge")
        assertEquals(Protocol.ART_FORMAT_BW_1BIT, message.artFormat)
        assertEquals(9L, message.artToken)
    }

    @Test
    fun `an edge above the protocol maximum decodes unchanged and is clamped later`() {
        // Decoding reports what arrived; §12.3 clamping is the router's and the codec's job, the
        // same division of labour as a version mismatch.
        assertEquals(200, ok(artCommandFields(maxEdge = 200)).argument)
    }

    @Test
    fun `absent art keys decode as zero rather than failing`() {
        val message = ok(artCommandFields(maxEdge = null, format = null, token = null))

        assertEquals(0, message.argument)
        assertEquals(0, message.artFormat)
        assertEquals(0L, message.artToken)
    }

    @Test
    fun `a wrong-typed art format is malformed`() {
        val invalid = assertInstanceOf(
            DecodeResult.Invalid::class.java,
            CommandCodec.decode(artCommandFields() + (Protocol.KEY_ART_FORMAT to "colour")),
        )
        assertEquals(Protocol.ERROR_MALFORMED, invalid.errorCode)
    }

    @Test
    fun `a wrong-typed art token is malformed`() {
        val invalid = assertInstanceOf(
            DecodeResult.Invalid::class.java,
            CommandCodec.decode(artCommandFields() + (Protocol.KEY_ART_TOKEN to 1.5)),
        )
        assertEquals(Protocol.ERROR_MALFORMED, invalid.errorCode)
    }

    @Test
    fun `an art token packed into a signed int comes back unsigned`() {
        assertEquals(4_294_967_295L, ok(artCommandFields(token = -1L)).artToken)
    }

    @Test
    fun `a command that is not about art still decodes with zeroed art fields`() {
        val message = ok(commandFields(Protocol.CMD_VOLUME_DELTA, argument = 5))

        assertEquals(0, message.artFormat)
        assertEquals(0L, message.artToken)
    }
}
