package app.klick.crypto

import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Timed, hybrid-signed (Ed25519 + ML-DSA-44 / FIPS 204), two-sided confirmation Secret Invite
 * Code protocol for Klick.
 *
 * Primary format (`KLICK2-<opaque-base64url>`):
 *  - Binary header: `magic[2] ('K','2') || nonce[16]`
 *  - SHA-256-CTR masked body:
 *    `id[32] || iat[8] || exp[8] || csLen[1] || cs || relayLen[1] || relay ||
 *     pqPubLen[2] || pqPub || pqSigLen[2] || pqSig || edSig[64]`
 *  - Integrity trailer: `sha256(header || maskedBody)[0..3]` (4 bytes catches any paste typo)
 *  - Base64URL (no padding) prefixed with `KLICK2-`
 *
 * Canonical signed bytes (EXACT format):
 *  `klick-connect|v2|<id>|<cs>|<iat>|<exp>|<nonce>|<relay>|<mldsa44PubB64>`
 *
 * Legacy read-only format `KLICK1-...` (Ed25519-only, `klick-connect|v1|...`) is still
 * accepted while peers migrate; every new invite is hybrid.
 *
 * Security invariants:
 *  - `id` is the full 32-byte Ed25519 public key (`iroh` EndpointId) hex-encoded (64 chars).
 *  - Short key hash (`XXXX-XXXX-XXXX`) is UX sanity-check ONLY; cryptographic checks use full `id`.
 *  - Strict max TTL cap (`3600s` = 1h) and tight clock-skew tolerance (`20s`, within 15–30s).
 *  - Nonce replay prevention enforced persistently in SQLCipher DB (`connect_nonces`).
 *  - `PAIR_ACK` and `PAIR_ACTIVE` are both hybrid-signed and bound to `(nonce, exp, senderId, receiverId)`.
 */
object KlickConnectProtocol {
    const val MAX_TTL_SEC: Long = 3600L // 1 hour strict cap
    const val CLOCK_SKEW_TOLERANCE_SEC: Long = 20L // tight 15–30s clock-skew tolerance
    // Pairing may finish after the invite's own short TTL (friend copied the code, confirmed late,
    // or delivery retried). Signed ack/active envelopes stay valid for this long past exp.
    const val PAIR_GRACE_SEC: Long = 24L * 3600L
    const val SCHEME_BASE = "klick://connect"
    const val CODE_PREFIX = "KLICK2-"
    const val LEGACY_CODE_PREFIX = "KLICK1-"
    private const val MAGIC_0: Byte = 0x4B // 'K'
    private const val MAGIC_V1: Byte = 0x31 // '1'
    private const val MAGIC_V2: Byte = 0x32 // '2'
    private const val NONCE_LEN = 16
    private const val CHECKSUM_LEN = 4

    val TTL_PRESETS: List<Pair<Long, String>> = listOf(
        60L to "1m",
        180L to "3m",
        300L to "5m",
        600L to "10m",
        3600L to "1h"
    )

    data class KlickConnectPayload(
        val id: String,       // 64-char lowercase hex Ed25519 pubkey (iroh EndpointId)
        val cs: String,       // uppercase callsign
        val iat: Long,        // issued-at epoch seconds
        val exp: Long,        // expires-at epoch seconds
        val nonce: String,    // random Base64URL-no-pad nonce
        val relay: String,    // optional relay URL ("" if absent)
        val sig: String,      // Base64URL-no-pad Ed25519 signature over canonical bytes
        val mldsa44PubB64: String = "", // Base64 (NO_WRAP) ML-DSA-44 public key (1312 B)
        val mldsa44SigB64: String = ""  // Base64URL-no-pad ML-DSA-44 signature (2420 B)
    ) {
        val isHybrid: Boolean
            get() = mldsa44PubB64.isNotBlank() || mldsa44SigB64.isNotBlank()

        fun canonicalBytes(): ByteArray =
            if (isHybrid) {
                "klick-connect|v2|$id|$cs|$iat|$exp|$nonce|$relay|$mldsa44PubB64".toByteArray(StandardCharsets.UTF_8)
            } else {
                "klick-connect|v1|$id|$cs|$iat|$exp|$nonce|$relay".toByteArray(StandardCharsets.UTF_8)
            }

        fun senderEd25519Bytes(): ByteArray? =
            CryptoPrimitives.fromHex(id)?.takeIf { it.size == 32 }

        fun senderMldsa44Bytes(): ByteArray? =
            if (mldsa44PubB64.isBlank()) null
            else try { Base64.decode(mldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { null }

        val senderPeerId: String
            get() = senderEd25519Bytes()?.let { CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(it)) } ?: ""

        val shortKeyHash: String
            get() = senderEd25519Bytes()?.let { shortKeyHashFromEd25519(it) } ?: id.take(12).uppercase()

        private fun encodeQueryString(): String {
            val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8.name()) }
            val parts = mutableListOf(
                "id=${enc(id)}",
                "cs=${enc(cs)}",
                "iat=$iat",
                "exp=$exp",
                "nonce=${enc(nonce)}"
            )
            if (relay.isNotEmpty()) parts += "relay=${enc(relay)}"
            if (isHybrid) {
                parts += "pq=${enc(mldsa44PubB64)}"
                parts += "pqsig=${enc(mldsa44SigB64)}"
            }
            parts += "sig=${enc(sig)}"
            return parts.joinToString("&")
        }

        fun toCustomSchemeUrl(): String = "$SCHEME_BASE?${encodeQueryString()}"

        /**
         * Encodes this signed invite into an opaque, checksummed, copy-paste-safe secret code:
         * `KLICK2-<base64url(magic[2] || nonce[16] || mask(body) || checksum[4])>`.
         */
        fun toSecretCode(): String {
            val idBytes = senderEd25519Bytes() ?: error("Invalid Ed25519 EndpointId")
            val nonceBytes = b64UrlDecode(nonce) ?: error("Invalid nonce")
            require(nonceBytes.size == NONCE_LEN) { "Nonce must be $NONCE_LEN bytes" }
            val sigBytes = b64UrlDecode(sig) ?: error("Invalid signature")
            require(sigBytes.size == Ed25519.SIGNATURE_SIZE) { "Signature must be 64 bytes" }
            val csBytes = cs.toByteArray(StandardCharsets.UTF_8)
            val relayBytes = relay.toByteArray(StandardCharsets.UTF_8)
            require(csBytes.size <= 64 && relayBytes.size <= 255) { "Field exceeds max length" }

            val hybrid = isHybrid
            val bodyBuf = if (hybrid) {
                val pqPubBytes = senderMldsa44Bytes()?.takeIf { MlDsa44.isValidPublicKey(it) }
                    ?: error("Invalid ML-DSA-44 public key")
                val pqSigBytes = b64UrlDecode(mldsa44SigB64)?.takeIf { MlDsa44.isValidSignature(it) }
                    ?: error("Invalid ML-DSA-44 signature")
                ByteBuffer.allocate(
                    32 + 8 + 8 + 1 + csBytes.size + 1 + relayBytes.size +
                        2 + pqPubBytes.size + 2 + pqSigBytes.size + Ed25519.SIGNATURE_SIZE
                ).apply {
                    put(idBytes)
                    putLong(iat)
                    putLong(exp)
                    put(csBytes.size.toByte())
                    put(csBytes)
                    put(relayBytes.size.toByte())
                    put(relayBytes)
                    putShort(pqPubBytes.size.toShort())
                    put(pqPubBytes)
                    putShort(pqSigBytes.size.toShort())
                    put(pqSigBytes)
                    put(sigBytes)
                }.array()
            } else {
                ByteBuffer.allocate(32 + 8 + 8 + 1 + csBytes.size + 1 + relayBytes.size + Ed25519.SIGNATURE_SIZE).apply {
                    put(idBytes)
                    putLong(iat)
                    putLong(exp)
                    put(csBytes.size.toByte())
                    put(csBytes)
                    put(relayBytes.size.toByte())
                    put(relayBytes)
                    put(sigBytes)
                }.array()
            }

            val maskedBody = maskBytes(bodyBuf, nonceBytes, if (hybrid) MASK_LABEL_V2 else MASK_LABEL_V1)
            val prefix = ByteArray(2 + NONCE_LEN + maskedBody.size).apply {
                this[0] = MAGIC_0
                this[1] = if (hybrid) MAGIC_V2 else MAGIC_V1
                System.arraycopy(nonceBytes, 0, this, 2, NONCE_LEN)
                System.arraycopy(maskedBody, 0, this, 2 + NONCE_LEN, maskedBody.size)
            }
            val checksum = CryptoPrimitives.sha256(prefix).copyOf(CHECKSUM_LEN)
            val full = ByteArray(prefix.size + CHECKSUM_LEN).apply {
                System.arraycopy(prefix, 0, this, 0, prefix.size)
                System.arraycopy(checksum, 0, this, prefix.size, CHECKSUM_LEN)
            }
            return (if (hybrid) CODE_PREFIX else LEGACY_CODE_PREFIX) + b64UrlEncode(full)
        }
    }

    sealed class ValidationResult {
        data class Valid(val payload: KlickConnectPayload) : ValidationResult()
        data class Expired(val payload: KlickConnectPayload, val reason: String) : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    data class PairAckPayload(
        val nonce: String,
        val exp: Long,
        val senderId: String,          // inviter's full Ed25519 pubkey hex (64 chars)
        val receiverId: String,        // accepter's full Ed25519 pubkey hex (64 chars)
        val receiverCs: String,        // callsign exactly as entered
        val receiverShortHash: String, // UX sanity check only
        val receiverX25519B64: String, // receiver's long-term X25519 public key (Base64 NO_WRAP)
        val receiverRelay: String = "", // receiver's relay URL so the creator can reach them
        val sigB64: String,            // Ed25519 signature by receiverId (Base64URL-no-pad)
        val receiverMldsa44PubB64: String = "", // receiver's ML-DSA-44 public key (Base64 NO_WRAP)
        val receiverMldsa44SigB64: String = ""  // ML-DSA-44 signature by receiverId (Base64URL-no-pad)
    ) {
        val isHybrid: Boolean
            get() = receiverMldsa44PubB64.isNotBlank() || receiverMldsa44SigB64.isNotBlank()

        fun canonicalBytes(): ByteArray {
            if (isHybrid) {
                return ("klick-pair-ack|v2|$nonce|$exp|$senderId|$receiverId|$receiverCs|" +
                    "$receiverShortHash|$receiverX25519B64|$receiverRelay|$receiverMldsa44PubB64")
                    .toByteArray(StandardCharsets.UTF_8)
            }
            val base = "klick-pair-ack|v1|$nonce|$exp|$senderId|$receiverId|$receiverCs|$receiverShortHash|$receiverX25519B64"
            return (if (receiverRelay.isNotEmpty()) "$base|$receiverRelay" else base)
                .toByteArray(StandardCharsets.UTF_8)
        }

        fun toJson(): String = JSONObject().apply {
            put("nonce", nonce)
            put("exp", exp)
            put("senderId", senderId)
            put("receiverId", receiverId)
            put("receiverCs", receiverCs)
            put("receiverShortHash", receiverShortHash)
            put("receiverX25519B64", receiverX25519B64)
            if (receiverRelay.isNotEmpty()) put("receiverRelay", receiverRelay)
            put("sigB64", sigB64)
            if (receiverMldsa44PubB64.isNotEmpty()) put("receiverMldsa44Pub", receiverMldsa44PubB64)
            if (receiverMldsa44SigB64.isNotEmpty()) put("receiverMldsa44Sig", receiverMldsa44SigB64)
        }.toString()

        companion object {
            fun fromJson(json: String): PairAckPayload? = try {
                val o = JSONObject(json)
                PairAckPayload(
                    nonce = o.getString("nonce"),
                    exp = o.getLong("exp"),
                    senderId = o.getString("senderId").lowercase(),
                    receiverId = o.getString("receiverId").lowercase(),
                    receiverCs = o.getString("receiverCs"),
                    receiverShortHash = o.getString("receiverShortHash"),
                    receiverX25519B64 = o.getString("receiverX25519B64"),
                    receiverRelay = o.optString("receiverRelay", ""),
                    sigB64 = o.getString("sigB64"),
                    receiverMldsa44PubB64 = o.optString("receiverMldsa44Pub", ""),
                    receiverMldsa44SigB64 = o.optString("receiverMldsa44Sig", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    data class PairActivePayload(
        val nonce: String,
        val exp: Long,
        val senderId: String,
        val receiverId: String,
        val senderCs: String,
        val senderShortHash: String,
        val senderX25519B64: String,
        val sigB64: String,
        val senderMldsa44PubB64: String = "",
        val senderMldsa44SigB64: String = ""
    ) {
        val isHybrid: Boolean
            get() = senderMldsa44PubB64.isNotBlank() || senderMldsa44SigB64.isNotBlank()

        fun canonicalBytes(): ByteArray =
            if (isHybrid) {
                ("klick-pair-active|v2|$nonce|$exp|$senderId|$receiverId|$senderCs|" +
                    "$senderShortHash|$senderX25519B64|$senderMldsa44PubB64")
                    .toByteArray(StandardCharsets.UTF_8)
            } else {
                "klick-pair-active|v1|$nonce|$exp|$senderId|$receiverId|$senderCs|$senderShortHash|$senderX25519B64"
                    .toByteArray(StandardCharsets.UTF_8)
            }

        fun toJson(): String = JSONObject().apply {
            put("nonce", nonce)
            put("exp", exp)
            put("senderId", senderId)
            put("receiverId", receiverId)
            put("senderCs", senderCs)
            put("senderShortHash", senderShortHash)
            put("senderX25519B64", senderX25519B64)
            put("sigB64", sigB64)
            if (senderMldsa44PubB64.isNotEmpty()) put("senderMldsa44Pub", senderMldsa44PubB64)
            if (senderMldsa44SigB64.isNotEmpty()) put("senderMldsa44Sig", senderMldsa44SigB64)
        }.toString()

        companion object {
            fun fromJson(json: String): PairActivePayload? = try {
                val o = JSONObject(json)
                PairActivePayload(
                    nonce = o.getString("nonce"),
                    exp = o.getLong("exp"),
                    senderId = o.getString("senderId").lowercase(),
                    receiverId = o.getString("receiverId").lowercase(),
                    senderCs = o.getString("senderCs"),
                    senderShortHash = o.getString("senderShortHash"),
                    senderX25519B64 = o.getString("senderX25519B64"),
                    sigB64 = o.getString("sigB64"),
                    senderMldsa44PubB64 = o.optString("senderMldsa44Pub", ""),
                    senderMldsa44SigB64 = o.optString("senderMldsa44Sig", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun normalizeCallsign(raw: String): String =
        raw.replace("|", "")
            .replace("\n", "")
            .replace("\r", "")
            .trim()
            .take(24)
            .ifBlank { "FRIEND" }

    fun shortKeyHashFromEd25519(ed25519Pub: ByteArray): String =
        CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(ed25519Pub))
            .take(12)
            .uppercase()
            .chunked(4)
            .joinToString("-")

    fun endpointIdHexFromEd25519(ed25519Pub: ByteArray): String =
        CryptoPrimitives.toHexLower(ed25519Pub)

    fun createSignedInvite(
        keystore: KeystoreManager,
        callsign: String,
        ttlSec: Long,
        relayUrl: String = "",
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): KlickConnectPayload {
        val identity = keystore.localIdentity()
        val idHex = endpointIdHexFromEd25519(identity.ed25519PublicKey)
        val cs = normalizeCallsign(callsign)
        val boundedTtl = ttlSec.coerceIn(30L, MAX_TTL_SEC)
        val exp = nowSec + boundedTtl
        val nonce = b64UrlEncode(CryptoPrimitives.randomBytes(16))
        val cleanRelay = relayUrl.trim().take(256)
        val pqPubB64 = Base64.encodeToString(identity.mldsa44PublicKey, Base64.NO_WRAP)

        val unsigned = KlickConnectPayload(idHex, cs, nowSec, exp, nonce, cleanRelay, "", pqPubB64, "")
        val sig = keystore.hybridSign(unsigned.canonicalBytes())
        return unsigned.copy(
            sig = b64UrlEncode(sig.ed25519Sig),
            mldsa44SigB64 = b64UrlEncode(sig.mldsa44Sig)
        )
    }

    /**
     * Short Ed25519-only companion code (`KLICK1-...`) carrying the same invite fields as a hybrid
     * `KLICK2-...` code. Used only for QR display, since the hybrid ML-DSA-44 key and signature
     * exceed QR capacity. Acks stay hybrid, so pairing still pins the peer's post-quantum key.
     */
    fun createLegacyCompanionCode(
        keystore: KeystoreManager,
        idHex: String,
        callsign: String,
        iat: Long,
        exp: Long,
        nonce: String,
        relayUrl: String = ""
    ): String? = try {
        val unsigned = KlickConnectPayload(
            id = idHex.lowercase(),
            cs = normalizeCallsign(callsign),
            iat = iat,
            exp = exp,
            nonce = nonce,
            relay = relayUrl.trim().take(256),
            sig = ""
        )
        val sig = keystore.ed25519Sign(unsigned.canonicalBytes())
        unsigned.copy(sig = b64UrlEncode(sig)).toSecretCode()
    } catch (_: Exception) {
        null
    }

    /** Safely parses `klick://connect?...` or `klick://connect#...` (zero third-party domain). */
    fun parseUri(uri: Uri?): KlickConnectPayload? {
        if (uri == null) return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: ""
        val rawParams = when {
            scheme == "klick" && host == "connect" -> {
                uri.encodedQuery?.takeIf { it.isNotBlank() }
                    ?: uri.encodedFragment?.takeIf { it.isNotBlank() }
                    ?: return null
            }
            else -> return null
        }
        return parseParamPairs(rawParams)
    }

    /** Decodes an opaque `KLICK2-...` (hybrid) or legacy `KLICK1-...` secret invite code. */
    fun parseSecretCode(raw: String?): KlickConnectPayload? {
        if (raw.isNullOrBlank()) return null
        val compact = raw.replace(Regex("\\s+"), "")
        return when {
            compact.startsWith(CODE_PREFIX, ignoreCase = false) ->
                parseSecretCodeV2(compact.substring(CODE_PREFIX.length))
            compact.startsWith(LEGACY_CODE_PREFIX, ignoreCase = false) ->
                parseSecretCodeV1(compact.substring(LEGACY_CODE_PREFIX.length))
            else -> null
        }
    }

    private fun parseSecretCodeV2(b64: String): KlickConnectPayload? {
        if (b64.length !in 4500..6500) return null
        val full = b64UrlDecode(b64) ?: return null
        val minLen = 2 + NONCE_LEN + (32 + 8 + 8 + 1 + 1 + 2 + 1 + 2 + 1 + Ed25519.SIGNATURE_SIZE) + CHECKSUM_LEN
        if (full.size < minLen) return null
        if (full[0] != MAGIC_0 || full[1] != MAGIC_V2) return null

        val prefixLen = full.size - CHECKSUM_LEN
        val prefix = full.copyOfRange(0, prefixLen)
        val receivedSum = full.copyOfRange(prefixLen, full.size)
        val expectedSum = CryptoPrimitives.sha256(prefix).copyOf(CHECKSUM_LEN)
        if (!CryptoPrimitives.constantTimeEquals(receivedSum, expectedSum)) return null

        val nonceBytes = full.copyOfRange(2, 2 + NONCE_LEN)
        val maskedBody = full.copyOfRange(2 + NONCE_LEN, prefixLen)
        val body = maskBytes(maskedBody, nonceBytes, MASK_LABEL_V2)
        return try {
            val buf = ByteBuffer.wrap(body)
            val idBytes = ByteArray(32).also { buf.get(it) }
            val iat = buf.long
            val exp = buf.long
            val csLen = buf.get().toInt() and 0xFF
            if (csLen !in 1..64 || buf.remaining() < csLen + 1 + 2 + 2 + Ed25519.SIGNATURE_SIZE) return null
            val cs = String(ByteArray(csLen).also { buf.get(it) }, StandardCharsets.UTF_8)
            val relayLen = buf.get().toInt() and 0xFF
            if (relayLen > 255 || buf.remaining() < relayLen + 2 + 2 + Ed25519.SIGNATURE_SIZE) return null
            val relay = if (relayLen > 0) {
                String(ByteArray(relayLen).also { buf.get(it) }, StandardCharsets.UTF_8)
            } else ""
            val pqPubLen = buf.short.toInt() and 0xFFFF
            if (pqPubLen != MlDsa44.PUBLIC_KEY_SIZE || buf.remaining() < pqPubLen + 2 + Ed25519.SIGNATURE_SIZE) return null
            val pqPubBytes = ByteArray(pqPubLen).also { buf.get(it) }
            val pqSigLen = buf.short.toInt() and 0xFFFF
            if (pqSigLen != MlDsa44.SIGNATURE_SIZE || buf.remaining() != pqSigLen + Ed25519.SIGNATURE_SIZE) return null
            val pqSigBytes = ByteArray(pqSigLen).also { buf.get(it) }
            val sigBytes = ByteArray(Ed25519.SIGNATURE_SIZE).also { buf.get(it) }

            val id = CryptoPrimitives.toHexLower(idBytes)
            val nonce = b64UrlEncode(nonceBytes)
            if (cs.isBlank() || cs.length > 24 || cs.contains('|')) return null
            KlickConnectPayload(
                id = id,
                cs = cs,
                iat = iat,
                exp = exp,
                nonce = nonce,
                relay = relay,
                sig = b64UrlEncode(sigBytes),
                mldsa44PubB64 = Base64.encodeToString(pqPubBytes, Base64.NO_WRAP),
                mldsa44SigB64 = b64UrlEncode(pqSigBytes)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSecretCodeV1(b64: String): KlickConnectPayload? {
        if (b64.length !in 140..700) return null
        val full = b64UrlDecode(b64) ?: return null
        val minLen = 2 + NONCE_LEN + (32 + 8 + 8 + 1 + 1 + 1 + Ed25519.SIGNATURE_SIZE) + CHECKSUM_LEN
        if (full.size < minLen) return null
        if (full[0] != MAGIC_0 || full[1] != MAGIC_V1) return null

        val prefixLen = full.size - CHECKSUM_LEN
        val prefix = full.copyOfRange(0, prefixLen)
        val receivedSum = full.copyOfRange(prefixLen, full.size)
        val expectedSum = CryptoPrimitives.sha256(prefix).copyOf(CHECKSUM_LEN)
        if (!CryptoPrimitives.constantTimeEquals(receivedSum, expectedSum)) return null

        val nonceBytes = full.copyOfRange(2, 2 + NONCE_LEN)
        val maskedBody = full.copyOfRange(2 + NONCE_LEN, prefixLen)
        val body = maskBytes(maskedBody, nonceBytes, MASK_LABEL_V1)
        return try {
            val buf = ByteBuffer.wrap(body)
            val idBytes = ByteArray(32).also { buf.get(it) }
            val iat = buf.long
            val exp = buf.long
            val csLen = buf.get().toInt() and 0xFF
            if (csLen !in 1..64 || buf.remaining() < csLen + 1 + Ed25519.SIGNATURE_SIZE) return null
            val cs = String(ByteArray(csLen).also { buf.get(it) }, StandardCharsets.UTF_8)
            val relayLen = buf.get().toInt() and 0xFF
            if (relayLen > 255 || buf.remaining() != relayLen + Ed25519.SIGNATURE_SIZE) return null
            val relay = if (relayLen > 0) {
                String(ByteArray(relayLen).also { buf.get(it) }, StandardCharsets.UTF_8)
            } else ""
            val sigBytes = ByteArray(Ed25519.SIGNATURE_SIZE).also { buf.get(it) }

            val id = CryptoPrimitives.toHexLower(idBytes)
            val nonce = b64UrlEncode(nonceBytes)
            val sig = b64UrlEncode(sigBytes)
            if (cs.isBlank() || cs.length > 24 || cs.contains('|')) return null
            KlickConnectPayload(id, cs, iat, exp, nonce, relay, sig)
        } catch (_: Exception) {
            null
        }
    }

    /** Extracts a `KLICK2-...` / legacy `KLICK1-...` code (or `klick://connect?...`) from raw text. */
    fun extractFromText(raw: String?): KlickConnectPayload? {
        if (raw.isNullOrBlank()) return null
        val text = raw.trim()
        // 1. Primary: secret hashed codes; tolerate spaces/newlines inside a wrapped paste.
        //    Hybrid KLICK2 is tried first so it wins if both kinds appear in one share text.
        for (prefix in listOf(CODE_PREFIX, LEGACY_CODE_PREFIX)) {
            var from = 0
            while (true) {
                val idx = text.indexOf(prefix, from)
                if (idx < 0) break
                val sb = StringBuilder(prefix)
                var i = idx + prefix.length
                while (i < text.length) {
                    val c = text[i]
                    if (c.isWhitespace()) {
                        i++
                    } else if (c.isLetterOrDigit() || c == '-' || c == '_') {
                        sb.append(c)
                        i++
                    } else {
                        break
                    }
                }
                parseSecretCode(sb.toString())?.let { return it }
                from = idx + prefix.length
            }
        }
        parseSecretCode(text)?.let { return it }
        // 2. Fallback: legacy klick://connect scheme
        val uriRegex = Regex("""klick://connect[?#][^\s]+""", RegexOption.IGNORE_CASE)
        for (match in uriRegex.findAll(text)) {
            val candidate = match.value.trimEnd('.', ',', ';', ')', ']', '>', '"', '\'')
            parseUrlString(candidate)?.let { return it }
        }
        return parseUrlString(text)
    }

    private fun maskBytes(input: ByteArray, nonce: ByteArray, label: String): ByteArray {
        val out = ByteArray(input.size)
        var blockIdx = 0
        var pos = 0
        val labelBytes = label.toByteArray(StandardCharsets.UTF_8)
        while (pos < input.size) {
            val idxBytes = ByteBuffer.allocate(4).putInt(blockIdx++).array()
            val stream = CryptoPrimitives.sha256(CryptoPrimitives.concat(labelBytes, nonce, idxBytes))
            val take = minOf(stream.size, input.size - pos)
            for (i in 0 until take) {
                out[pos + i] = (input[pos + i].toInt() xor stream[i].toInt()).toByte()
            }
            pos += take
        }
        return out
    }

    fun parseUrlString(raw: String): KlickConnectPayload? {
        return try {
            val trimmed = raw.trim()
            if (trimmed.length > 9000) return null
            parseUri(Uri.parse(trimmed))
        } catch (_: Exception) {
            null
        }
    }

    private fun parseParamPairs(encoded: String): KlickConnectPayload? {
        if (encoded.isBlank() || encoded.length > 9000) return null
        val map = linkedMapOf<String, String>()
        for (pair in encoded.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = decodePart(pair.substring(0, eq)) ?: return null
            val value = decodePart(pair.substring(eq + 1)) ?: return null
            // Reject duplicate parameter injection attempts
            if (key in map) return null
            map[key] = value
        }
        val id = map["id"]?.lowercase()?.trim() ?: return null
        val cs = map["cs"]?.trim() ?: return null
        val iat = map["iat"]?.toLongOrNull() ?: return null
        val exp = map["exp"]?.toLongOrNull() ?: return null
        val nonce = map["nonce"]?.trim() ?: return null
        val relay = map["relay"]?.trim() ?: ""
        val sig = map["sig"]?.trim() ?: return null
        val pq = map["pq"]?.trim() ?: ""
        val pqSig = map["pqsig"]?.trim() ?: ""
        if (id.length != 64 || cs.isBlank() || cs.length > 24 || cs.contains('|')) return null
        if (nonce.length !in 16..64 || relay.length > 256 || sig.isBlank() || sig.length > 128) return null
        if (pq.length > 2000 || pqSig.length > 4000) return null
        return KlickConnectPayload(id, cs, iat, exp, nonce, relay, sig, pq, pqSig)
    }

    /**
     * Verifies hybrid Ed25519 + ML-DSA-44 signatures (or legacy Ed25519-only) over canonical
     * bytes, strict TTL cap, and tight clock-skew bounds.
     * Nonce replay check is performed separately against SQLCipher `connect_nonces`.
     */
    fun verifyInvite(
        payload: KlickConnectPayload,
        myEndpointIdHex: String,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): ValidationResult {
        val pub = payload.senderEd25519Bytes() ?: return ValidationResult.Invalid("This code is damaged. Ask for a new one.")
        if (payload.id.equals(myEndpointIdHex, ignoreCase = true)) {
            return ValidationResult.Invalid("This is your own code — send it to your friend instead.")
        }
        if (payload.cs.contains('|') || payload.cs.isBlank() || payload.cs.length > 24) {
            return ValidationResult.Invalid("This code is damaged. Ask for a new one.")
        }
        if (payload.relay.isNotEmpty() && !payload.relay.startsWith("https://") && !payload.relay.startsWith("http://")) {
            return ValidationResult.Invalid("This code is damaged. Ask for a new one.")
        }
        val sigBytes = b64UrlDecode(payload.sig)
        if (sigBytes == null || sigBytes.size != Ed25519.SIGNATURE_SIZE) {
            return ValidationResult.Invalid("This code is damaged. Ask for a new one.")
        }
        val sigOk = try {
            if (payload.isHybrid) {
                val pqPub = payload.senderMldsa44Bytes()
                val pqSig = b64UrlDecode(payload.mldsa44SigB64)
                if (pqPub == null || pqSig == null) {
                    false
                } else {
                    HybridSignatureVerifier.verify(pub, pqPub, payload.canonicalBytes(), sigBytes, pqSig)
                }
            } else {
                Ed25519.verify(pub, payload.canonicalBytes(), sigBytes)
            }
        } catch (_: Exception) {
            false
        }
        if (!sigOk) {
            return ValidationResult.Invalid("This code doesn't check out — it may have been altered in transit. Ask for a new one.")
        }
        // Strict timestamp & TTL bounds
        if (payload.exp <= payload.iat) {
            return ValidationResult.Invalid("This code is damaged. Ask for a new one.")
        }
        if (payload.exp - payload.iat > MAX_TTL_SEC) {
            return ValidationResult.Invalid("This code is valid for too long. Ask for a new one.")
        }
        if (payload.iat > nowSec + CLOCK_SKEW_TOLERANCE_SEC) {
            return ValidationResult.Invalid("Your phone's clock is ahead of your friend's. Check the time and try again.")
        }
        if (nowSec >= payload.exp) {
            return ValidationResult.Expired(payload, "This code has expired. Ask your friend for a new one.")
        }
        return ValidationResult.Valid(payload)
    }

    fun signPairAck(
        keystore: KeystoreManager,
        nonce: String,
        exp: Long,
        senderId: String,
        receiverCallsign: String,
        receiverRelay: String = ""
    ): PairAckPayload {
        val identity = keystore.localIdentity()
        val receiverId = endpointIdHexFromEd25519(identity.ed25519PublicKey)
        val cs = normalizeCallsign(receiverCallsign)
        val cleanRelay = receiverRelay.trim().take(256)
        val shortHash = shortKeyHashFromEd25519(identity.ed25519PublicKey)
        val xPubB64 = Base64.encodeToString(identity.x25519PublicKey, Base64.NO_WRAP)
        val pqPubB64 = Base64.encodeToString(identity.mldsa44PublicKey, Base64.NO_WRAP)
        val unsigned = PairAckPayload(
            nonce = nonce,
            exp = exp,
            senderId = senderId.lowercase(),
            receiverId = receiverId,
            receiverCs = cs,
            receiverShortHash = shortHash,
            receiverX25519B64 = xPubB64,
            receiverRelay = cleanRelay,
            sigB64 = "",
            receiverMldsa44PubB64 = pqPubB64
        )
        val sig = keystore.hybridSign(unsigned.canonicalBytes())
        return unsigned.copy(
            sigB64 = b64UrlEncode(sig.ed25519Sig),
            receiverMldsa44SigB64 = b64UrlEncode(sig.mldsa44Sig)
        )
    }

    fun verifyPairAck(
        ack: PairAckPayload,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        if (nowSec >= ack.exp + PAIR_GRACE_SEC) return false
        val pub = CryptoPrimitives.fromHex(ack.receiverId)?.takeIf { it.size == 32 } ?: return false
        val xPub = try { Base64.decode(ack.receiverX25519B64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        if (xPub.size != 32) return false
        val sig = b64UrlDecode(ack.sigB64) ?: return false
        if (sig.size != Ed25519.SIGNATURE_SIZE) return false
        return try {
            if (ack.isHybrid) {
                val pqPub = try { Base64.decode(ack.receiverMldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
                val pqSig = b64UrlDecode(ack.receiverMldsa44SigB64) ?: return false
                HybridSignatureVerifier.verify(pub, pqPub, ack.canonicalBytes(), sig, pqSig)
            } else {
                Ed25519.verify(pub, ack.canonicalBytes(), sig)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun signPairActive(
        keystore: KeystoreManager,
        nonce: String,
        exp: Long,
        receiverId: String,
        senderCallsign: String
    ): PairActivePayload {
        val identity = keystore.localIdentity()
        val senderId = endpointIdHexFromEd25519(identity.ed25519PublicKey)
        val cs = normalizeCallsign(senderCallsign)
        val shortHash = shortKeyHashFromEd25519(identity.ed25519PublicKey)
        val xPubB64 = Base64.encodeToString(identity.x25519PublicKey, Base64.NO_WRAP)
        val pqPubB64 = Base64.encodeToString(identity.mldsa44PublicKey, Base64.NO_WRAP)
        val unsigned = PairActivePayload(
            nonce = nonce,
            exp = exp,
            senderId = senderId,
            receiverId = receiverId.lowercase(),
            senderCs = cs,
            senderShortHash = shortHash,
            senderX25519B64 = xPubB64,
            sigB64 = "",
            senderMldsa44PubB64 = pqPubB64
        )
        val sig = keystore.hybridSign(unsigned.canonicalBytes())
        return unsigned.copy(
            sigB64 = b64UrlEncode(sig.ed25519Sig),
            senderMldsa44SigB64 = b64UrlEncode(sig.mldsa44Sig)
        )
    }

    fun verifyPairActive(
        active: PairActivePayload,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        if (nowSec >= active.exp + PAIR_GRACE_SEC) return false
        val pub = CryptoPrimitives.fromHex(active.senderId)?.takeIf { it.size == 32 } ?: return false
        val xPub = try { Base64.decode(active.senderX25519B64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        if (xPub.size != 32) return false
        val sig = b64UrlDecode(active.sigB64) ?: return false
        if (sig.size != Ed25519.SIGNATURE_SIZE) return false
        return try {
            if (active.isHybrid) {
                val pqPub = try { Base64.decode(active.senderMldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
                val pqSig = b64UrlDecode(active.senderMldsa44SigB64) ?: return false
                HybridSignatureVerifier.verify(pub, pqPub, active.canonicalBytes(), sig, pqSig)
            } else {
                Ed25519.verify(pub, active.canonicalBytes(), sig)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun decodePart(raw: String): String? = try {
        URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        null
    }

    private fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun b64UrlDecode(s: String): ByteArray? = try {
        Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    } catch (_: Exception) {
        null
    }

    private const val MASK_LABEL_V1 = "klick-code-mask-v1"
    private const val MASK_LABEL_V2 = "klick-code-mask-v2"
}
