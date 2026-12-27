package app.klick.crypto

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Privacy-preserving DHT discovery & signed presence envelopes:
 *  - Rotating hourly & daily rendezvous topics via HMAC-SHA256(sharedSecret, "klick-dht-v2:" + epoch)
 *  - Presence payloads encrypted with ChaCha20-Poly1305, signed with Ed25519,
 *    with strict timestamp window and replay-nonce cache.
 */
object CryptoProtocol {
    const val HOURLY_WINDOW_SECONDS = 3600L
    const val DAILY_WINDOW_SECONDS = 86_400L
    const val DEFAULT_MAX_SKEW_SEC = 300L
    private const val MAGIC = 0x42545031 // "BTP1"
    private const val NONCE_SIZE = 12
    private const val SIG_SIZE = 64

    fun currentEpochWindow(
        windowSeconds: Long = HOURLY_WINDOW_SECONDS,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Long = nowEpochSec / windowSeconds

    fun deriveDhtTopic(
        sharedSecret: ByteArray,
        epochWindow: Long,
        prefix: String = "klick-dht-v2:"
    ): ByteArray {
        val input = "$prefix$epochWindow".toByteArray(StandardCharsets.UTF_8)
        return HkdfSha256.hmacSha256(sharedSecret, input)
    }

    fun deriveDhtTopicHex(
        sharedSecret: ByteArray,
        epochWindow: Long,
        prefix: String = "klick-dht-v2:"
    ): String = CryptoPrimitives.toHexLower(deriveDhtTopic(sharedSecret, epochWindow, prefix))

    /** 20-byte info_hash for Mainline BitTorrent DHT (BEP-5). */
    fun deriveInfoHash20(sharedSecret: ByteArray, epochWindow: Long): ByteArray =
        deriveDhtTopic(sharedSecret, epochWindow).copyOf(20)

    fun derivePresenceKey(sharedSecret: ByteArray, topic: ByteArray): ByteArray =
        HkdfSha256.derive(
            salt = topic,
            ikm = sharedSecret,
            info = "klick-presence-key-v2".toByteArray(StandardCharsets.UTF_8),
            length = 32
        )

    /**
     * Serialized wire envelope:
     * [magic:4][timestampSec:8][nonce:12][ctLen:2][ciphertext+polyTag][ed25519Sig:64]
     * Signature covers everything preceding it + topic bytes to prevent cross-topic replay.
     */
    fun sealPresenceEnvelope(
        sharedSecret: ByteArray,
        topic: ByteArray,
        plaintext: ByteArray,
        signFn: (ByteArray) -> ByteArray,
        timestampSec: Long = System.currentTimeMillis() / 1000L
    ): ByteArray {
        val key = derivePresenceKey(sharedSecret, topic)
        val nonce = CryptoPrimitives.randomBytes(NONCE_SIZE)
        val aad = ByteBuffer.allocate(8 + topic.size)
            .putLong(timestampSec)
            .put(topic)
            .array()
        val ciphertext = ChaCha20Poly1305.seal(key, nonce, plaintext, aad)
        CryptoPrimitives.wipe(key)

        val body = ByteBuffer.allocate(4 + 8 + NONCE_SIZE + 2 + ciphertext.size)
            .putInt(MAGIC)
            .putLong(timestampSec)
            .put(nonce)
            .putShort(ciphertext.size.toShort())
            .put(ciphertext)
            .array()

        val sig = signFn(CryptoPrimitives.concat(topic, body))
        return CryptoPrimitives.concat(body, sig)
    }

    fun openPresenceEnvelope(
        sharedSecret: ByteArray,
        topic: ByteArray,
        expectedSenderEd25519Pub: ByteArray,
        envelope: ByteArray,
        replayGuard: ReplayGuard? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        maxSkewSec: Long = DEFAULT_MAX_SKEW_SEC
    ): ByteArray? {
        val minSize = 4 + 8 + NONCE_SIZE + 2 + ChaCha20Poly1305.TAG_SIZE + SIG_SIZE
        if (envelope.size < minSize) return null
        val buf = ByteBuffer.wrap(envelope)
        if (buf.int != MAGIC) return null
        val timestampSec = buf.long
        if (abs(nowEpochSec - timestampSec) > maxSkewSec) return null

        val nonce = ByteArray(NONCE_SIZE)
        buf.get(nonce)
        val ctLen = buf.short.toInt() and 0xFFFF
        val bodyLen = 4 + 8 + NONCE_SIZE + 2 + ctLen
        if (bodyLen + SIG_SIZE != envelope.size) return null

        val body = envelope.copyOfRange(0, bodyLen)
        val sig = envelope.copyOfRange(bodyLen, envelope.size)

        // Verify Ed25519 signature BEFORE allocating/decrypting payload
        if (!Ed25519.verify(expectedSenderEd25519Pub, CryptoPrimitives.concat(topic, body), sig)) {
            return null
        }

        // Strict replay protection
        if (replayGuard != null && !replayGuard.accept(nonce, timestampSec, nowEpochSec, maxSkewSec)) {
            return null
        }

        val ciphertext = envelope.copyOfRange(4 + 8 + NONCE_SIZE + 2, bodyLen)
        val aad = ByteBuffer.allocate(8 + topic.size)
            .putLong(timestampSec)
            .put(topic)
            .array()
        val key = derivePresenceKey(sharedSecret, topic)
        return try {
            ChaCha20Poly1305.open(key, nonce, ciphertext, aad)
        } finally {
            CryptoPrimitives.wipe(key)
        }
    }
}

/** Tracks recently accepted nonces within the skew window to block replay/poisoning attacks. */
class ReplayGuard(private val maxEntries: Int = 2048) {
    private val seen = ConcurrentHashMap<String, Long>()

    fun accept(nonce: ByteArray, timestampSec: Long, nowEpochSec: Long, maxSkewSec: Long): Boolean {
        val id = CryptoPrimitives.toHexLower(nonce)
        if (seen.size > maxEntries) {
            val cutoff = nowEpochSec - maxSkewSec
            seen.entries.removeIf { it.value < cutoff }
        }
        return seen.putIfAbsent(id, timestampSec) == null
    }

    fun clear() = seen.clear()
}
