package app.klick.crypto

import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner
import java.security.SecureRandom

/** Authenticity tag attached to every hybrid-signed envelope. */
object Hybrid {
    const val MODE = "hybrid-ed25519-mldsa44-fips204"
}

/**
 * ML-DSA-44 (FIPS 204) via Bouncy Castle's lightweight API. Pure computation with no
 * JCA provider registration, so it works the same on Android and the JVM.
 *
 * Sizes: private key encoded 2560 B, public key 1312 B, signature 2420 B.
 */
object MlDsa44 {
    const val PUBLIC_KEY_SIZE = 1312
    const val PRIVATE_KEY_SIZE = 2560
    const val SIGNATURE_SIZE = 2420

    private val params: MLDSAParameters = MLDSAParameters.ml_dsa_44
    private val random = SecureRandom()

    /** Returns (privateKeyEncoded: ByteArray, publicKeyEncoded: ByteArray). */
    @Synchronized
    fun generateKeyPair(): Pair<ByteArray, ByteArray> {
        val gen = MLDSAKeyPairGenerator()
        gen.init(MLDSAKeyGenerationParameters(random, params))
        val kp = gen.generateKeyPair()
        val priv = kp.getPrivate() as MLDSAPrivateKeyParameters
        val pub = kp.getPublic() as MLDSAPublicKeyParameters
        return priv.encoded to pub.encoded
    }

    /** Derives the 1312-byte public key from a 2560-byte encoded private key. */
    fun publicFromPrivate(privateKey: ByteArray): ByteArray? {
        if (privateKey.size != PRIVATE_KEY_SIZE) return null
        return try {
            val priv = MLDSAPrivateKeyParameters(params, privateKey)
            priv.publicKeyParameters.encoded
        } catch (_: Throwable) {
            null
        }
    }

    fun sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        require(privateKey.size == PRIVATE_KEY_SIZE) { "ML-DSA-44 private key must be $PRIVATE_KEY_SIZE bytes" }
        val signer = MLDSASigner()
        signer.init(true, MLDSAPrivateKeyParameters(params, privateKey))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE || signature.size != SIGNATURE_SIZE) return false
        return try {
            val verifier = MLDSASigner()
            verifier.init(false, MLDSAPublicKeyParameters(params, publicKey))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (_: Throwable) {
            false
        }
    }

    fun isValidPublicKey(bytes: ByteArray?): Boolean = bytes != null && bytes.size == PUBLIC_KEY_SIZE

    fun isValidPrivateKey(bytes: ByteArray?): Boolean = bytes != null && bytes.size == PRIVATE_KEY_SIZE

    fun isValidSignature(bytes: ByteArray?): Boolean = bytes != null && bytes.size == SIGNATURE_SIZE
}

data class HybridSignature(
    val ed25519Sig: ByteArray,
    val mldsa44Sig: ByteArray
)

/**
 * Hybrid signature check: a message is accepted only if BOTH the classical Ed25519 signature
 * and the post-quantum ML-DSA-44 signature verify over the exact same canonical bytes.
 */
object HybridSignatureVerifier {
    fun verify(
        ed25519PublicKey: ByteArray,
        mldsa44PublicKey: ByteArray,
        message: ByteArray,
        ed25519Signature: ByteArray,
        mldsa44Signature: ByteArray,
        expectedMldsa44PublicKey: ByteArray? = null
    ): Boolean {
        if (expectedMldsa44PublicKey != null && !expectedMldsa44PublicKey.contentEquals(mldsa44PublicKey)) {
            return false
        }
        if (ed25519PublicKey.size != 32 || ed25519Signature.size != Ed25519.SIGNATURE_SIZE) return false
        val edOk = try {
            Ed25519.verify(ed25519PublicKey, message, ed25519Signature)
        } catch (_: Throwable) {
            false
        }
        if (!edOk) return false
        return MlDsa44.verify(mldsa44PublicKey, message, mldsa44Signature)
    }
}
