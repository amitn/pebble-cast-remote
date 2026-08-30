package com.example.pebblecast.protocol

/**
 * A decoded watch → phone message (protocol.md §8).
 *
 * [requestId] is a `uint32` widened into a `Long`, so it is always in `0..4294967295` and never
 * negative. [argument] is the `int32` ARGUMENT key, 0 when the watch omitted it.
 *
 * [artFormat] and [artToken] are the two extra keys `CMD_GET_ART` carries (§12.1). They default
 * to 0 — "absent" — so every other command decodes exactly as it did before this revision, and a
 * caller that predates album art keeps compiling. For `CMD_GET_ART` the triple the router needs
 * is ([argument] = requested max edge, [artFormat], [artToken]); see [ArtRequest].
 */
data class CommandMessage(
    val version: Int,
    val requestId: Long,
    val command: Int,
    val argument: Int,
    val artFormat: Int = 0,
    val artToken: Long = 0L,
)

/** Why a decode failed, mapped to an `ERROR_*` code (protocol.md §8). */
sealed interface DecodeResult {

    /** The message was well-formed. Its [CommandMessage.version] still has to be checked. */
    data class Ok(val message: CommandMessage) : DecodeResult

    /**
     * The message could not be understood. [errorCode] is a `Protocol.ERROR_*` value — always
     * [Protocol.ERROR_MALFORMED] in this revision — and [reason] is short human-readable text
     * suitable for the watch's 48-byte ERROR_TEXT field.
     */
    data class Invalid(val errorCode: Int, val reason: String) : DecodeResult
}

/**
 * Decodes the platform-neutral key → value map that a `PebbleDictionary` reduces to.
 *
 * Values arrive as Int/Long/String (protocol.md §8); `Byte` and `Short` are accepted too since
 * they are exactly representable integers and cost nothing to tolerate. Anything else —
 * `String` where a number belongs, `Double`, `Boolean`, `null` — is a type error, not something
 * to coerce.
 *
 * The rules, from protocol.md §6:
 *  * PROTOCOL_VERSION, MESSAGE_TYPE and REQUEST_ID are on every message; COMMAND is on every
 *    watch → phone command. A missing or wrong-typed one of those is
 *    [Protocol.ERROR_MALFORMED] (§6.6) — never fatal, always answered.
 *  * ARGUMENT is optional; absent means 0 (§1). Present but wrong-typed is still malformed.
 *  * ART_FORMAT and ART_TOKEN follow the same rule: absent means 0, present-but-wrong-typed is
 *    [Protocol.ERROR_MALFORMED] (§6.6). They are decoded for every command, not just
 *    `CMD_GET_ART`, because §1 makes them ordinary optional keys and a receiver must tolerate
 *    their absence rather than branch on the command code to decide whether to look.
 *  * Unknown keys are ignored (§1).
 *  * A version *mismatch* is NOT a decode failure. Decoding reports the version it found and
 *    [CommandRouter] compares it, because a mismatch has its own error code and still gets a
 *    full STATUS (§6.7).
 *  * An unknown command *code* is not a decode failure either: it decodes fine and the router
 *    answers [Protocol.ERROR_UNSUPPORTED] (§3).
 */
object CommandCodec {

    /** Mask for widening a `uint32` request ID into a non-negative `Long`. */
    private const val UINT32_MASK = 0xFFFF_FFFFL

    fun decode(fields: Map<Int, Any?>): DecodeResult {
        val version = fields.integerOrNull(Protocol.KEY_PROTOCOL_VERSION)
            ?: return malformed(fields, Protocol.KEY_PROTOCOL_VERSION, "version")

        // MESSAGE_TYPE is optional to *decode* — it is not part of CommandMessage — but if the
        // watch sent one it has to be a COMMAND. A STATUS arriving from the watch is a bug on
        // the far side, and answering ERROR_MALFORMED says so without dropping the link.
        if (fields.containsKey(Protocol.KEY_MESSAGE_TYPE) && fields[Protocol.KEY_MESSAGE_TYPE] != null) {
            val messageType = fields.integerOrNull(Protocol.KEY_MESSAGE_TYPE)
                ?: return DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Bad message type")
            if (messageType.toInt() != Protocol.MSG_COMMAND) {
                return DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Not a command")
            }
        }

        val requestId = fields.integerOrNull(Protocol.KEY_REQUEST_ID)
            ?: return malformed(fields, Protocol.KEY_REQUEST_ID, "request id")

        val command = fields.integerOrNull(Protocol.KEY_COMMAND)
            ?: return malformed(fields, Protocol.KEY_COMMAND, "command")

        // Absent ARGUMENT means 0 (§1); present-but-wrong-typed is malformed.
        val argument: Long = if (fields[Protocol.KEY_ARGUMENT] == null) {
            0L
        } else {
            fields.integerOrNull(Protocol.KEY_ARGUMENT)
                ?: return DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Bad argument")
        }

        val artFormat: Long = if (fields[Protocol.KEY_ART_FORMAT] == null) {
            0L
        } else {
            fields.integerOrNull(Protocol.KEY_ART_FORMAT)
                ?: return DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Bad art format")
        }

        val artToken: Long = if (fields[Protocol.KEY_ART_TOKEN] == null) {
            0L
        } else {
            fields.integerOrNull(Protocol.KEY_ART_TOKEN)
                ?: return DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Bad art token")
        }

        return DecodeResult.Ok(
            CommandMessage(
                version = version.toInt(),
                // REQUEST_ID is a uint32 on the wire. A sender that packed a large one into a
                // signed Int would deliver it negative; masking recovers the unsigned value and
                // is a no-op for the small IDs the watch actually sends.
                requestId = requestId and UINT32_MASK,
                command = command.toInt(),
                // ARGUMENT is an int32; saturate rather than wrap if something wider arrives.
                argument = argument.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                // ART_FORMAT is a uint8: a value outside 0..255 is not a format this or any
                // revision defines, so it is carried through as-is and rejected downstream as
                // ERROR_UNSUPPORTED rather than silently wrapped into a legal-looking 1 or 2.
                artFormat = artFormat.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                // ART_TOKEN is a uint32, like REQUEST_ID, and masks the same way.
                artToken = artToken and UINT32_MASK,
            )
        )
    }

    /**
     * Best-effort REQUEST_ID for a reply to a message that failed to decode, so an error still
     * correlates with the command that caused it where possible. 0 means "unsolicited", which
     * is exactly what an unreadable request ID should look like to the watch.
     */
    internal fun bestEffortRequestId(fields: Map<Int, Any?>): Long =
        (fields.integerOrNull(Protocol.KEY_REQUEST_ID) ?: 0L) and UINT32_MASK

    /** Distinguishes an absent required key from a present one of the wrong type. */
    private fun malformed(fields: Map<Int, Any?>, key: Int, name: String): DecodeResult.Invalid =
        if (fields[key] == null) {
            DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Missing $name")
        } else {
            DecodeResult.Invalid(Protocol.ERROR_MALFORMED, "Bad $name")
        }

    /** The integer at [key], or null if it is absent, null, or not an integral type. */
    private fun Map<Int, Any?>.integerOrNull(key: Int): Long? = when (val raw = this[key]) {
        is Byte -> raw.toLong()
        is Short -> raw.toLong()
        is Int -> raw.toLong()
        is Long -> raw
        else -> null
    }
}
