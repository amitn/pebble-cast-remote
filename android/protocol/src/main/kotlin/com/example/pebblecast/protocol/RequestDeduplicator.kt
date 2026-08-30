package com.example.pebblecast.protocol

/**
 * Remembers the last [capacity] request IDs that were actually applied, so a retried
 * state-changing command does not take effect twice — protocol.md §6.2: "a retried
 * `CMD_VOLUME_DELTA` must not move volume twice".
 *
 * `CMD_GET_STATUS` is idempotent and must never be passed through here; [CommandRouter]
 * answers it before consulting the deduplicator.
 *
 * Not thread-safe by itself. The app module serialises command handling (protocol.md §8), so
 * no locking is paid for here.
 */
class RequestDeduplicator(private val capacity: Int = 8) {

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    /** Applied IDs, oldest first. Bounded at [capacity]; the oldest is evicted on overflow. */
    private val applied = ArrayDeque<Long>(capacity)

    /** False when [requestId] is one of the remembered applied IDs, i.e. this is a retry. */
    fun shouldApply(requestId: Long): Boolean = !applied.contains(requestId)

    /**
     * Record [requestId] as applied. Re-marking an ID already remembered keeps its original
     * position, so a retry cannot keep an old ID alive and push a newer one out.
     */
    fun markApplied(requestId: Long) {
        if (applied.contains(requestId)) return
        applied.addLast(requestId)
        while (applied.size > capacity) {
            applied.removeFirst()
        }
    }
}
