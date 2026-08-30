package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * protocol.md §6.5 / §10: "UTF-8 truncation never splits a code point".
 *
 * All test data is written with `\u` escapes rather than literal glyphs, so these assertions
 * hold whatever encoding a checkout, editor or CI machine decides to use for the source file.
 */
class TruncateUtf8Test {

    private companion object {
        /** U+00E9 LATIN SMALL LETTER E WITH ACUTE - 1 char, 2 UTF-8 bytes. */
        const val E_ACUTE = "\u00E9"

        /** U+1F355 SLICE OF PIZZA - a surrogate pair (2 chars), 4 UTF-8 bytes. */
        const val PIZZA = "\uD83C\uDF55"

        /** U+20AC EURO SIGN - 1 char, 3 UTF-8 bytes. */
        const val EURO = "\u20AC"
    }

    @Test
    fun `a string within budget is returned unchanged`() {
        assertEquals("Big Buck Bunny", truncateUtf8("Big Buck Bunny", 60))
    }

    @Test
    fun `a string exactly on budget is returned unchanged`() {
        val value = "abcde"
        assertEquals(value, truncateUtf8(value, 5))
    }

    @Test
    fun `ascii is cut at the byte budget`() {
        assertEquals("abcde", truncateUtf8("abcdefghij", 5))
    }

    @Test
    fun `the budget is bytes and not chars`() {
        // Ten pizzas: 20 chars, 40 bytes. A char-counting implementation would keep ten of them.
        val tenPizzas = PIZZA.repeat(10)
        assertEquals(20, tenPizzas.length)
        assertEquals(40, tenPizzas.utf8Size())

        val truncated = truncateUtf8(tenPizzas, 20)
        assertEquals(20, truncated.utf8Size(), "budget is counted in bytes")
        assertEquals(10, truncated.length, "20 bytes is only five 4-byte code points")
        assertEquals(PIZZA.repeat(5), truncated)
    }

    @Test
    fun `a cut landing mid two-byte sequence drops the whole sequence`() {
        // 3 x U+00E9 = 6 bytes: C3 A9 C3 A9 C3 A9. A budget of 5 lands on the A9 of the third.
        val value = E_ACUTE.repeat(3)
        assertEquals(6, value.utf8Size())

        val truncated = truncateUtf8(value, 5)

        assertEquals(E_ACUTE.repeat(2), truncated)
        assertEquals(4, truncated.utf8Size())
        assertTrue(truncated.utf8Size() <= 5, "never over budget")
        assertTrue(truncated.isWellFormedUtf8(), "never a half sequence")
    }

    @Test
    fun `a cut landing mid four-byte sequence drops the whole code point`() {
        // 3 x U+1F355 = 12 bytes: F0 9F 8D 95 repeated. A budget of 6 lands two bytes into the
        // second pizza; the whole surrogate pair has to go, not half of it.
        val value = PIZZA.repeat(3)
        assertEquals(12, value.utf8Size())

        val truncated = truncateUtf8(value, 6)

        assertEquals(PIZZA, truncated)
        assertEquals(4, truncated.utf8Size())
        assertTrue(truncated.isWellFormedUtf8())
        assertEquals(2, truncated.length, "one non-BMP code point is two chars")
        assertEquals(1, truncated.codePointCount(0, truncated.length), "and one code point")
    }

    @Test
    fun `a cut landing mid three-byte sequence drops the whole code point`() {
        val value = EURO.repeat(2) // 6 bytes
        assertEquals(6, value.utf8Size())

        val truncated = truncateUtf8(value, 4) // lands on the second byte of the second EURO

        assertEquals(EURO, truncated)
        assertEquals(3, truncated.utf8Size())
        assertTrue(truncated.isWellFormedUtf8())
    }

    /**
     * The property that actually matters, checked at every budget from 0 to past the end: the
     * result is always valid UTF-8, always within budget, and always a code-point prefix of the
     * input.
     */
    @Test
    fun `every budget yields valid in-budget utf8 that is a prefix of the input`() {
        val value = "Caf" + E_ACUTE + " " + PIZZA + " Na" + "\u00EF" + "ve " + EURO + "5"
        for (budget in 0..(value.utf8Size() + 4)) {
            val truncated = truncateUtf8(value, budget)
            assertTrue(
                truncated.utf8Size() <= budget,
                "budget $budget produced ${truncated.utf8Size()} bytes",
            )
            assertTrue(truncated.isWellFormedUtf8(), "budget $budget produced invalid UTF-8")
            assertTrue(value.startsWith(truncated), "budget $budget produced a non-prefix")
        }
        // And a budget at or beyond the encoded size keeps everything.
        assertEquals(value, truncateUtf8(value, value.utf8Size()))
        assertEquals(value, truncateUtf8(value, value.utf8Size() + 1))
    }

    @Test
    fun `a budget smaller than the first code point yields an empty string`() {
        assertEquals("", truncateUtf8(PIZZA, 3))
        assertEquals("", truncateUtf8(E_ACUTE, 1))
    }

    @Test
    fun `a non-positive budget yields an empty string rather than throwing`() {
        assertEquals("", truncateUtf8("anything", 0))
        assertEquals("", truncateUtf8("anything", -7))
    }

    @Test
    fun `an empty string survives any budget`() {
        assertEquals("", truncateUtf8("", 0))
        assertEquals("", truncateUtf8("", 60))
    }
}
