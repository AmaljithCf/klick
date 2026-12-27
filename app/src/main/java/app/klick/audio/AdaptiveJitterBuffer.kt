package app.klick.audio

import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Adaptive 40ms–160ms playout jitter buffer with RFC 3550 smoothed jitter estimation
 * and packet-loss concealment (PLC) smooth fade-out so cross-continental voice stays
 * natural even under 5–15% loss and 250ms+ jitter spikes.
 */
class AdaptiveJitterBuffer(
    private val minFrames: Int = 2, // 40ms
    private val maxFrames: Int = 8  // 160ms
) {
    data class JitterFrame(val seq: Int, val codec: Byte, val payload: ByteArray, val arrivalMs: Long)

    private val queue = TreeMap<Int, JitterFrame>()
    private var nextSeq: Int? = null
    private var lastArrivalMs = 0L
    private var lastTransitDelta = 0.0
    private var smoothedJitterMs = 20.0
    private var lastPcm = ShortArray(VoiceCodec.FRAME_SAMPLES)
    private var consecutiveLoss = 0

    @Synchronized
    fun targetDepthFrames(): Int {
        val desired = ((smoothedJitterMs * 2.0) / VoiceCodec.FRAME_DURATION_MS).toInt() + 1
        return desired.coerceIn(minFrames, maxFrames)
    }

    @Synchronized
    fun push(seq: Int, codec: Byte, payload: ByteArray, nowMs: Long = System.currentTimeMillis()) {
        if (lastArrivalMs > 0L) {
            val transit = (nowMs - lastArrivalMs).toDouble()
            val d = abs(transit - lastTransitDelta)
            smoothedJitterMs += (d - smoothedJitterMs) / 16.0
            lastTransitDelta = transit
        }
        lastArrivalMs = nowMs

        val expected = nextSeq
        if (expected != null && seq < expected - 1) return // too late, discard
        queue[seq] = JitterFrame(seq, codec, payload, nowMs)
        // Bound buffer size during burst spikes
        while (queue.size > maxFrames * 2) {
            queue.pollFirstEntry()
        }
    }

    @Synchronized
    fun isReadyToPlay(): Boolean = queue.size >= targetDepthFrames()

    /** Pops the next frame in sequence order, rebuilding lost frames from FEC, else PLC fade-out. */
    @Synchronized
    fun pop(
        decodeFn: (Byte, ByteArray) -> ShortArray,
        fecDecodeFn: ((Byte, ByteArray) -> ShortArray?)? = null
    ): ShortArray? {
        if (queue.isEmpty()) return null
        val seq = nextSeq ?: queue.firstKey().also { nextSeq = it }
        val exact = queue.remove(seq)
        if (exact != null) {
            nextSeq = seq + 1
            consecutiveLoss = 0
            val pcm = decodeFn(exact.codec, exact.payload)
            lastPcm = pcm
            return pcm
        }
        // If queue holds much newer packets, advance to avoid permanent stall
        val earliest = queue.firstKey()
        if (earliest - seq > maxFrames) {
            nextSeq = earliest
            return pop(decodeFn, fecDecodeFn)
        }
        // In-band FEC: the next packet carries a compressed copy of this lost frame
        if (fecDecodeFn != null) {
            val next = queue[seq + 1]
            if (next != null) {
                val recovered = fecDecodeFn(next.codec, next.payload)
                if (recovered != null) {
                    nextSeq = seq + 1
                    consecutiveLoss++
                    lastPcm = recovered
                    return recovered
                }
            }
        }
        // Packet-loss concealment: smoothly decay previous frame
        nextSeq = seq + 1
        consecutiveLoss++
        if (consecutiveLoss > 4) return ShortArray(VoiceCodec.FRAME_SAMPLES)
        val gain = (1.0f - consecutiveLoss * 0.22f).coerceAtLeast(0.1f)
        return ShortArray(lastPcm.size) { i -> (lastPcm[i] * gain).toInt().toShort() }
    }

    @Synchronized
    fun clear() {
        queue.clear()
        nextSeq = null
        consecutiveLoss = 0
        lastArrivalMs = 0L
    }

    @Synchronized
    fun size(): Int = queue.size
}
