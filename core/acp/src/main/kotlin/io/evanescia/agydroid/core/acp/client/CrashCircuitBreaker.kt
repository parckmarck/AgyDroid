package io.evanescia.agydroid.core.acp.client

/**
 * Sliding-window crash circuit breaker (`3` unexpected exits within `60s` by default).
 * Prevents runaway process-restart loops from exhausting battery or Android 12+ phantom process quotas.
 */
class CrashCircuitBreaker(
    val windowMs: Long = DEFAULT_WINDOW_MS,
    val tripThreshold: Int = DEFAULT_TRIP_THRESHOLD,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val crashTimestamps = ArrayDeque<Long>()
    private var tripped = false

    val isOpen: Boolean
        get() = synchronized(lock) { tripped }

    fun recentCrashCount(): Int = synchronized(lock) {
        pruneLocked(clockMs())
        crashTimestamps.size
    }

    /**
     * Records an unexpected process exit and returns `true` if the circuit breaker is now OPEN
     * (meaning automatic restarts MUST stop until [reset] is invoked).
     */
    fun recordUnexpectedExit(): Boolean = synchronized(lock) {
        val now = clockMs()
        pruneLocked(now)
        crashTimestamps.addLast(now)
        if (crashTimestamps.size >= tripThreshold) {
            tripped = true
        }
        tripped
    }

    fun reset() = synchronized(lock) {
        crashTimestamps.clear()
        tripped = false
    }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (crashTimestamps.isNotEmpty() && crashTimestamps.first() < cutoff) {
            crashTimestamps.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_WINDOW_MS: Long = 60_000L
        const val DEFAULT_TRIP_THRESHOLD: Int = 3
    }
}
