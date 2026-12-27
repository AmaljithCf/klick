package app.klick.p2p

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Generous per-peer safety limiter for incoming audio datagrams only.
 * Never throttles or drops iroh handshakes — connectivity and network handoffs always succeed.
 */
class PeerRateLimiter(
    private val maxTokens: Double = 150.0,
    private val refillPerSecond: Double = 120.0
) {
    private data class Bucket(var tokens: Double, var lastRefillMs: Long)
    private val buckets = ConcurrentHashMap<String, Bucket>()
    private val allowedCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)

    private val _stats = MutableStateFlow(RateLimitStats())
    val stats: StateFlow<RateLimitStats> = _stats.asStateFlow()

    @Synchronized
    fun allowAudio(peerId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (buckets.size > 512) {
            val cutoff = nowMs - 120_000L
            buckets.entries.removeIf { it.value.lastRefillMs < cutoff }
        }
        val bucket = buckets.getOrPut(peerId) { Bucket(maxTokens, nowMs) }
        val elapsedSec = (nowMs - bucket.lastRefillMs).coerceAtLeast(0L) / 1000.0
        bucket.tokens = (bucket.tokens + elapsedSec * refillPerSecond).coerceAtMost(maxTokens)
        bucket.lastRefillMs = nowMs
        return if (bucket.tokens >= 1.0) {
            bucket.tokens -= 1.0
            allowedCount.incrementAndGet()
            true
        } else {
            droppedCount.incrementAndGet()
            false
        }
    }

    fun publishStats() {
        _stats.value = RateLimitStats(
            audioAllowed = allowedCount.get(),
            audioDropped = droppedCount.get()
        )
    }

    fun resetPeer(peerId: String) {
        buckets.remove(peerId)
    }
}
