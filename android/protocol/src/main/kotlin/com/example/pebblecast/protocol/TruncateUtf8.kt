package com.example.pebblecast.protocol

/**
 * Truncate [value] so its UTF-8 encoding is at most [maxBytes] bytes, cutting only on a code
 * point boundary (protocol.md §6.5).
 *
 * The budget is counted in **bytes, not characters**, and excludes any terminating NUL, since
 * a JVM String is not NUL-terminated. The watch's buffers are C arrays whose size includes the
 * NUL, so call sites pass `Protocol.*_MAX_BYTES - 1`.
 *
 * Cutting on a code point boundary means two things on the JVM, and this implementation gets
 * both right by working on the encoded bytes rather than on chars:
 *  * a multi-byte sequence (é = 2 bytes, 😀 = 4 bytes) is never split mid-sequence, so the
 *    result is always valid UTF-8 that the watch's `strlen`/text layer can render;
 *  * a non-BMP code point is two Kotlin chars (a surrogate pair) but one code point, and a
 *    lone surrogate can never survive here — its four encoded bytes are dropped together.
 *
 * A non-positive [maxBytes] yields an empty string rather than throwing; a caller that
 * misconfigures a budget should still be able to send a STATUS.
 */
fun truncateUtf8(value: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return value

    // `end` is the exclusive cut point. bytes[end] is the first byte that will be dropped; if
    // it is a UTF-8 continuation byte (0b10xxxxxx) the cut lands inside a multi-byte sequence,
    // so walk back until `end` points at a lead byte (or at an ASCII byte, or at 0).
    var end = maxBytes
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    return String(bytes, 0, end, Charsets.UTF_8)
}
