package app.klick.bluetooth

import app.klick.crypto.ChaCha20Poly1305
import app.klick.crypto.CryptoPrimitives
import app.klick.crypto.Ed25519
import app.klick.crypto.HkdfSha256
import app.klick.crypto.HybridSignatureVerifier
import app.klick.crypto.KeystoreManager
import app.klick.crypto.MlDsa44
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

data class BleSessionKeys(
    val transcript: ByteArray,
    val hostIdentityKey: ByteArray,
    val peerIdentityKey: ByteArray,
    val pairSharedSecret: ByteArray,
    val sasEmojis: List<String>,
    val sasNumeric: String,
    val hostConfirmTag: ByteArray,
    val peerConfirmTag: ByteArray
) {
    fun wipe() {
        CryptoPrimitives.wipe(hostIdentityKey)
        CryptoPrimitives.wipe(peerIdentityKey)
        CryptoPrimitives.wipe(pairSharedSecret)
        CryptoPrimitives.wipe(hostConfirmTag)
        CryptoPrimitives.wipe(peerConfirmTag)
    }
}

data class VerifiedBleIdentity(
    val ed25519PublicKey: ByteArray,
    val x25519PublicKey: ByteArray,
    val callsign: String,
    val mldsa44PublicKey: ByteArray? = null
) {
    val peerId: String
        get() = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(ed25519PublicKey))
}

/**
 * Cryptographic framing for authenticated BLE pairing:
 *  1. Ephemeral X25519 ECDH before ANY callsign or long-term key crosses the air.
 *  2. Transcript-bound HKDF-SHA256 derives directional session keys, long-term sharedSecret,
 *     4-emoji + 6-digit SAS, and distinct host/peer confirmation HMAC tags.
 *  3. Identity bundles are hybrid-signed (Ed25519 + ML-DSA-44) and sealed with ChaCha20-Poly1305.
 */
object BleProtocol {
    fun deriveSessionKeys(
        ecdhSecret: ByteArray,
        hostEphemeralPub: ByteArray,
        peerEphemeralPub: ByteArray
    ): BleSessionKeys {
        require(ecdhSecret.size == 32)
        require(hostEphemeralPub.size == 32)
        require(peerEphemeralPub.size == 32)

        val transcript = CryptoPrimitives.concat(
            "klick-ble-v2".toByteArray(StandardCharsets.UTF_8),
            hostEphemeralPub,
            peerEphemeralPub
        )
        val prk = HkdfSha256.extract(salt = transcript, ikm = ecdhSecret)
        return try {
            val hostIdKey = HkdfSha256.expand(prk, "host-id".toByteArray(StandardCharsets.UTF_8), 32)
            val peerIdKey = HkdfSha256.expand(prk, "peer-id".toByteArray(StandardCharsets.UTF_8), 32)
            val sharedSecret = HkdfSha256.expand(prk, "pair-shared".toByteArray(StandardCharsets.UTF_8), 32)
            val sasBytes = HkdfSha256.expand(prk, "sas".toByteArray(StandardCharsets.UTF_8), 32)
            val hostTag = HkdfSha256.expand(prk, "confirm-host".toByteArray(StandardCharsets.UTF_8), 32)
            val peerTag = HkdfSha256.expand(prk, "confirm-peer".toByteArray(StandardCharsets.UTF_8), 32)
            BleSessionKeys(
                transcript = transcript,
                hostIdentityKey = hostIdKey,
                peerIdentityKey = peerIdKey,
                pairSharedSecret = sharedSecret,
                sasEmojis = KeystoreManager.deriveSasEmojis(sasBytes),
                sasNumeric = KeystoreManager.deriveSasNumeric(sasBytes),
                hostConfirmTag = hostTag,
                peerConfirmTag = peerTag
            )
        } finally {
            CryptoPrimitives.wipe(prk)
        }
    }

    /**
     * Wire format: [nonce:12][ciphertext + polyTag]
     * Plaintext v2 (hybrid): [ed25519Pub:32][x25519Pub:32][mldsa44Pub:1312][callsignLen:1][callsignUtf8][ed25519Sig:64][mldsa44Sig:2420]
     * Both signatures cover transcript || unsigned.
     */
    fun sealIdentityBundle(
        sessionKey: ByteArray,
        transcript: ByteArray,
        keystore: KeystoreManager,
        callsign: String
    ): ByteArray {
        val identity = keystore.localIdentity()
        val nameBytes = callsign.trim().ifBlank { "Friend" }.take(24).toByteArray(StandardCharsets.UTF_8)
        val unsigned = ByteBuffer.allocate(32 + 32 + MlDsa44.PUBLIC_KEY_SIZE + 1 + nameBytes.size)
            .put(identity.ed25519PublicKey)
            .put(identity.x25519PublicKey)
            .put(identity.mldsa44PublicKey)
            .put(nameBytes.size.toByte())
            .put(nameBytes)
            .array()
        val sig = keystore.hybridSign(CryptoPrimitives.concat(transcript, unsigned))
        val plaintext = CryptoPrimitives.concat(unsigned, sig.ed25519Sig, sig.mldsa44Sig)
        val nonce = CryptoPrimitives.randomBytes(ChaCha20Poly1305.NONCE_SIZE)
        val sealed = ChaCha20Poly1305.seal(sessionKey, nonce, plaintext, transcript)
        return CryptoPrimitives.concat(nonce, sealed)
    }

    fun openIdentityBundle(
        sessionKey: ByteArray,
        transcript: ByteArray,
        packet: ByteArray
    ): VerifiedBleIdentity? {
        if (packet.size <= ChaCha20Poly1305.NONCE_SIZE + ChaCha20Poly1305.TAG_SIZE) return null
        val nonce = packet.copyOfRange(0, ChaCha20Poly1305.NONCE_SIZE)
        val ct = packet.copyOfRange(ChaCha20Poly1305.NONCE_SIZE, packet.size)
        val plain = ChaCha20Poly1305.open(sessionKey, nonce, ct, transcript) ?: return null

        val v2Header = 32 + 32 + MlDsa44.PUBLIC_KEY_SIZE + 1
        val v2Trailer = Ed25519.SIGNATURE_SIZE + MlDsa44.SIGNATURE_SIZE
        if (plain.size >= v2Header + v2Trailer) {
            val nameLen = plain[v2Header - 1].toInt() and 0xFF
            val unsignedLen = v2Header + nameLen
            if (nameLen > 48 || unsignedLen + v2Trailer != plain.size) return null
            val edPub = plain.copyOfRange(0, 32)
            val xPub = plain.copyOfRange(32, 64)
            val pqPub = plain.copyOfRange(64, 64 + MlDsa44.PUBLIC_KEY_SIZE)
            val unsigned = plain.copyOfRange(0, unsignedLen)
            val message = CryptoPrimitives.concat(transcript, unsigned)
            val edSig = plain.copyOfRange(unsignedLen, unsignedLen + Ed25519.SIGNATURE_SIZE)
            val pqSig = plain.copyOfRange(unsignedLen + Ed25519.SIGNATURE_SIZE, plain.size)
            if (!HybridSignatureVerifier.verify(edPub, pqPub, message, edSig, pqSig)) return null
            val callsign = String(plain.copyOfRange(v2Header, unsignedLen), StandardCharsets.UTF_8)
                .trim()
                .ifBlank { "Friend" }
                .take(48)
            return VerifiedBleIdentity(edPub, xPub, callsign, pqPub)
        }

        // Legacy v1 bundle (Ed25519 only): [ed25519Pub:32][x25519Pub:32][callsignLen:1][callsignUtf8][ed25519Sig:64]
        if (plain.size < 32 + 32 + 1 + 64) return null
        val edPub = plain.copyOfRange(0, 32)
        val xPub = plain.copyOfRange(32, 64)
        val nameLen = plain[64].toInt() and 0xFF
        val unsignedLen = 65 + nameLen
        if (unsignedLen + 64 != plain.size || nameLen > 48) return null

        val unsigned = plain.copyOfRange(0, unsignedLen)
        val sig = plain.copyOfRange(unsignedLen, plain.size)
        if (!Ed25519.verify(edPub, CryptoPrimitives.concat(transcript, unsigned), sig)) {
            return null
        }
        val callsign = String(plain.copyOfRange(65, unsignedLen), StandardCharsets.UTF_8)
            .trim()
            .ifBlank { "Friend" }
            .take(48)
        return VerifiedBleIdentity(edPub, xPub, callsign)
    }

    /** Chunks a payload into MTU-safe BLE frames with a 2-byte header: [index][total][data]. */
    fun chunk(data: ByteArray, maxChunkPayload: Int): List<ByteArray> {
        val safeMax = maxChunkPayload.coerceAtLeast(18)
        val total = ((data.size + safeMax - 1) / safeMax).coerceAtLeast(1)
        require(total <= 255) { "BLE payload too large" }
        val out = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * safeMax
            val end = minOf(start + safeMax, data.size)
            val frame = ByteArray(2 + (end - start))
            frame[0] = i.toByte()
            frame[1] = total.toByte()
            System.arraycopy(data, start, frame, 2, end - start)
            out.add(frame)
        }
        return out
    }
}

internal class BleChunkAssembler {
    private var expectedTotal = 0
    private val chunks = mutableMapOf<Int, ByteArray>()

    fun reset() {
        expectedTotal = 0
        chunks.clear()
    }

    fun append(frame: ByteArray): ByteArray? {
        if (frame.size < 2) return null
        val index = frame[0].toInt() and 0xFF
        val total = frame[1].toInt() and 0xFF
        if (total == 0 || index >= total) return null
        if (expectedTotal != total) {
            expectedTotal = total
            chunks.clear()
        }
        chunks[index] = frame.copyOfRange(2, frame.size)
        if (chunks.size != total) return null
        var size = 0
        for (i in 0 until total) size += chunks[i]?.size ?: return null
        val out = ByteArray(size)
        var off = 0
        for (i in 0 until total) {
            val part = chunks[i]!!
            System.arraycopy(part, 0, out, off, part.size)
            off += part.size
        }
        reset()
        return out
    }
}
