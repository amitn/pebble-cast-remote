package com.example.pebblecast.protocol

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** protocol.md §6.2 - the phone remembers the last 8 applied request IDs. */
class RequestDeduplicatorTest {

    @Test
    fun `an unseen id is applied`() {
        val dedup = RequestDeduplicator()
        assertTrue(dedup.shouldApply(1L))
    }

    @Test
    fun `shouldApply does not itself remember anything`() {
        val dedup = RequestDeduplicator()
        assertTrue(dedup.shouldApply(1L))
        assertTrue(dedup.shouldApply(1L), "asking twice must not consume the id")
    }

    @Test
    fun `an applied id is suppressed`() {
        val dedup = RequestDeduplicator()
        dedup.markApplied(42L)
        assertFalse(dedup.shouldApply(42L))
        assertTrue(dedup.shouldApply(43L))
    }

    @Test
    fun `the default capacity remembers eight ids`() {
        val dedup = RequestDeduplicator()
        for (id in 1L..8L) dedup.markApplied(id)
        for (id in 1L..8L) {
            assertFalse(dedup.shouldApply(id), "id $id should still be remembered")
        }
    }

    /** The eviction case the brief calls out: the ninth distinct ID pushes the first out. */
    @Test
    fun `the ninth distinct id evicts the first`() {
        val dedup = RequestDeduplicator()
        for (id in 1L..8L) dedup.markApplied(id)

        dedup.markApplied(9L)

        assertTrue(dedup.shouldApply(1L), "the oldest id is evicted")
        assertFalse(dedup.shouldApply(2L), "everything newer is kept")
        assertFalse(dedup.shouldApply(8L))
        assertFalse(dedup.shouldApply(9L))
    }

    @Test
    fun `eviction is first in first out across many ids`() {
        val dedup = RequestDeduplicator()
        for (id in 1L..20L) dedup.markApplied(id)

        for (id in 1L..12L) assertTrue(dedup.shouldApply(id), "id $id should have been evicted")
        for (id in 13L..20L) assertFalse(dedup.shouldApply(id), "id $id should be remembered")
    }

    @Test
    fun `re-marking an id does not duplicate it or push a newer one out`() {
        val dedup = RequestDeduplicator()
        for (id in 1L..8L) dedup.markApplied(id)

        repeat(5) { dedup.markApplied(4L) }

        for (id in 1L..8L) assertFalse(dedup.shouldApply(id), "id $id must survive a re-mark")
    }

    @Test
    fun `a custom capacity is honoured`() {
        val dedup = RequestDeduplicator(capacity = 2)
        dedup.markApplied(1L)
        dedup.markApplied(2L)
        assertFalse(dedup.shouldApply(1L))

        dedup.markApplied(3L)

        assertTrue(dedup.shouldApply(1L))
        assertFalse(dedup.shouldApply(2L))
        assertFalse(dedup.shouldApply(3L))
    }

    @Test
    fun `large uint32 ids are remembered exactly`() {
        val dedup = RequestDeduplicator()
        val big = 4_294_967_295L // 0xFFFFFFFF, the largest uint32 request id
        dedup.markApplied(big)
        assertFalse(dedup.shouldApply(big))
        assertTrue(dedup.shouldApply(big - 1L))
    }

    @Test
    fun `a non-positive capacity is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { RequestDeduplicator(capacity = 0) }
        assertThrows(IllegalArgumentException::class.java) { RequestDeduplicator(capacity = -1) }
    }
}
