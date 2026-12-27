package app.klick.crypto

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin cryptographic primitives verified against RFCs so Klick runs
 * identical modern cryptography across Android API 26–36 with zero native SDK deps:
 *  - RFC 5869 HKDF-SHA256
 *  - RFC 8439 ChaCha20-Poly1305 AEAD
 *  - RFC 7748 X25519 (constant-time Montgomery ladder, 16-limb radix 2^16)
 *  - RFC 8032 Ed25519 (extended twisted Edwards coordinates)
 *  - RFC 7693 BLAKE2b + RFC 9106 Argon2id (memory-hard KDF for backups)
 */
object CryptoPrimitives {
    val secureRandom = SecureRandom()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun toHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(digits[v ushr 4])
            append(digits[v and 0x0F])
        }
    }

    fun toFingerprintColonHex(bytes: ByteArray): String =
        bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    fun fromHex(hex: String): ByteArray? {
        val clean = hex.replace(":", "").replace(" ", "").trim()
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = clean[i * 2].digitToIntOrNull(16) ?: return null
            val lo = clean[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    fun wipe(bytes: ByteArray?) {
        bytes?.fill(0)
    }

    fun readIntLe(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    fun writeIntLe(buf: ByteArray, off: Int, value: Int) {
        buf[off] = value.toByte()
        buf[off + 1] = (value ushr 8).toByte()
        buf[off + 2] = (value ushr 16).toByte()
        buf[off + 3] = (value ushr 24).toByte()
    }

    fun readLongLe(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24) or
            ((buf[off + 4].toLong() and 0xFFL) shl 32) or
            ((buf[off + 5].toLong() and 0xFFL) shl 40) or
            ((buf[off + 6].toLong() and 0xFFL) shl 48) or
            ((buf[off + 7].toLong() and 0xFFL) shl 56)

    fun writeLongLe(buf: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) buf[off + i] = (value ushr (i * 8)).toByte()
    }
}

/** RFC 5869 HKDF-SHA256. */
object HkdfSha256 {
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val actualKey = if (key.isEmpty()) ByteArray(32) else key
        mac.init(SecretKeySpec(actualKey, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 0..(255 * 32)) { "Invalid HKDF length: $length" }
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copy)
            offset += copy
            counter++
        }
        CryptoPrimitives.wipe(t)
        return out
    }

    fun derive(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = extract(salt, ikm)
        return try {
            expand(prk, info, length)
        } finally {
            CryptoPrimitives.wipe(prk)
        }
    }
}

/** RFC 8439 ChaCha20-Poly1305 AEAD. */
object ChaCha20Poly1305 {
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 12
    const val TAG_SIZE = 16

    private val P_POLY = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val CLAMP_MASK = BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16)

    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        require(key.size == KEY_SIZE) { "ChaCha20-Poly1305 key must be 32 bytes" }
        require(nonce.size == NONCE_SIZE) { "ChaCha20-Poly1305 nonce must be 12 bytes" }
        val polyKey = ByteArray(32)
        val block0 = chacha20Block(key, 0, nonce)
        System.arraycopy(block0, 0, polyKey, 0, 32)
        CryptoPrimitives.wipe(block0)

        val ciphertext = chacha20Xor(key, 1, nonce, plaintext)
        val tag = poly1305Tag(polyKey, aad, ciphertext)
        CryptoPrimitives.wipe(polyKey)

        val out = ByteArray(ciphertext.size + TAG_SIZE)
        System.arraycopy(ciphertext, 0, out, 0, ciphertext.size)
        System.arraycopy(tag, 0, out, ciphertext.size, TAG_SIZE)
        return out
    }

    fun open(key: ByteArray, nonce: ByteArray, ciphertextAndTag: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? {
        require(key.size == KEY_SIZE) { "ChaCha20-Poly1305 key must be 32 bytes" }
        require(nonce.size == NONCE_SIZE) { "ChaCha20-Poly1305 nonce must be 12 bytes" }
        if (ciphertextAndTag.size < TAG_SIZE) return null

        val ctLen = ciphertextAndTag.size - TAG_SIZE
        val ciphertext = ciphertextAndTag.copyOfRange(0, ctLen)
        val receivedTag = ciphertextAndTag.copyOfRange(ctLen, ciphertextAndTag.size)

        val polyKey = ByteArray(32)
        val block0 = chacha20Block(key, 0, nonce)
        System.arraycopy(block0, 0, polyKey, 0, 32)
        CryptoPrimitives.wipe(block0)

        val expectedTag = poly1305Tag(polyKey, aad, ciphertext)
        CryptoPrimitives.wipe(polyKey)

        if (!CryptoPrimitives.constantTimeEquals(expectedTag, receivedTag)) {
            return null
        }
        return chacha20Xor(key, 1, nonce, ciphertext)
    }

    fun nonceFromCounter(counter: Long): ByteArray {
        val nonce = ByteArray(NONCE_SIZE)
        CryptoPrimitives.writeLongLe(nonce, 4, counter)
        return nonce
    }

    private fun rotl(v: Int, c: Int): Int = (v shl c) or (v ushr (32 - c))

    private fun quarterRound(state: IntArray, a: Int, b: Int, c: Int, d: Int) {
        state[a] += state[b]; state[d] = rotl(state[d] xor state[a], 16)
        state[c] += state[d]; state[b] = rotl(state[b] xor state[c], 12)
        state[a] += state[b]; state[d] = rotl(state[d] xor state[a], 8)
        state[c] += state[d]; state[b] = rotl(state[b] xor state[c], 7)
    }

    internal fun chacha20Block(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val initial = IntArray(16)
        initial[0] = 0x61707865
        initial[1] = 0x3320646e
        initial[2] = 0x79622d32
        initial[3] = 0x6b206574
        for (i in 0 until 8) initial[4 + i] = CryptoPrimitives.readIntLe(key, i * 4)
        initial[12] = counter
        initial[13] = CryptoPrimitives.readIntLe(nonce, 0)
        initial[14] = CryptoPrimitives.readIntLe(nonce, 4)
        initial[15] = CryptoPrimitives.readIntLe(nonce, 8)

        val work = initial.copyOf()
        for (i in 0 until 10) {
            quarterRound(work, 0, 4, 8, 12)
            quarterRound(work, 1, 5, 9, 13)
            quarterRound(work, 2, 6, 10, 14)
            quarterRound(work, 3, 7, 11, 15)
            quarterRound(work, 0, 5, 10, 15)
            quarterRound(work, 1, 6, 11, 12)
            quarterRound(work, 2, 7, 8, 13)
            quarterRound(work, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            CryptoPrimitives.writeIntLe(out, i * 4, work[i] + initial[i])
        }
        return out
    }

    private fun chacha20Xor(key: ByteArray, startCounter: Int, nonce: ByteArray, input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var counter = startCounter
        var off = 0
        while (off < input.size) {
            val stream = chacha20Block(key, counter++, nonce)
            val take = minOf(64, input.size - off)
            for (i in 0 until take) {
                out[off + i] = (input[off + i].toInt() xor stream[i].toInt()).toByte()
            }
            CryptoPrimitives.wipe(stream)
            off += take
        }
        return out
    }

    private fun poly1305Tag(oneTimeKey: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val rBytes = oneTimeKey.copyOfRange(0, 16)
        val sBytes = oneTimeKey.copyOfRange(16, 32)
        val r = bytesLeToBigInt(rBytes).and(CLAMP_MASK)
        val s = bytesLeToBigInt(sBytes)

        var acc = BigInteger.ZERO
        fun feedBlock(block: ByteArray) {
            val n = bytesLeToBigInt(block).setBit(block.size * 8)
            acc = acc.add(n).multiply(r).mod(P_POLY)
        }

        // Exact RFC 8439 §2.8.1 framing: pad16(aad) || pad16(ct) || le64(len(aad)) || le64(len(ct))
        fun feedPadded16(data: ByteArray) {
            var off = 0
            while (off + 16 <= data.size) {
                feedBlock(data.copyOfRange(off, off + 16))
                off += 16
            }
            val rem = data.size - off
            if (rem > 0) {
                val padded = ByteArray(16)
                System.arraycopy(data, off, padded, 0, rem)
                feedBlock(padded)
            }
        }

        feedPadded16(aad)
        feedPadded16(ciphertext)
        val lengths = ByteArray(16)
        CryptoPrimitives.writeLongLe(lengths, 0, aad.size.toLong())
        CryptoPrimitives.writeLongLe(lengths, 8, ciphertext.size.toLong())
        feedBlock(lengths)

        acc = acc.add(s)
        return bigIntToBytesLe(acc, 16)
    }

    private fun bytesLeToBigInt(le: ByteArray): BigInteger {
        val be = ByteArray(le.size)
        for (i in le.indices) be[le.size - 1 - i] = le[i]
        return BigInteger(1, be)
    }

    private fun bigIntToBytesLe(value: BigInteger, length: Int): ByteArray {
        val out = ByteArray(length)
        val be = value.toByteArray()
        for (i in 0 until length) {
            val idx = be.size - 1 - i
            out[i] = if (idx >= 0) be[idx] else 0
        }
        return out
    }
}

/**
 * RFC 7748 X25519 using constant-time 16-limb field arithmetic (TweetNaCl style).
 * Zero secret-dependent branches or memory accesses.
 */
object X25519 {
    const val KEY_SIZE = 32
    val BASE_POINT = ByteArray(32).apply { this[0] = 9 }
    private val A24 = LongArray(16).apply { this[0] = 0xDB41L; this[1] = 1L }

    fun generatePrivateKey(): ByteArray {
        val sk = CryptoPrimitives.randomBytes(KEY_SIZE)
        clampScalar(sk)
        return sk
    }

    fun publicFromPrivate(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE_POINT)

    fun scalarMult(scalar: ByteArray, uCoord: ByteArray): ByteArray {
        require(scalar.size == KEY_SIZE) { "X25519 scalar must be 32 bytes" }
        require(uCoord.size == KEY_SIZE) { "X25519 u-coordinate must be 32 bytes" }

        val z = scalar.copyOf()
        clampScalar(z)
        val u = uCoord.copyOf()
        u[31] = (u[31].toInt() and 0x7F).toByte() // RFC 7748 §5: mask MSB of u

        val x = unpack25519(u)
        val a = LongArray(16).apply { this[0] = 1L }
        val b = x.copyOf()
        val c = LongArray(16)
        val d = LongArray(16).apply { this[0] = 1L }
        val e = LongArray(16)
        val f = LongArray(16)

        for (i in 254 downTo 0) {
            val r = (z[i ushr 3].toInt() ushr (i and 7)) and 1
            sel25519(a, b, r)
            sel25519(c, d, r)
            add(e, a, c)
            sub(a, a, c)
            add(c, b, d)
            sub(b, b, d)
            sq(d, e)
            sq(f, a)
            mul(a, c, a)
            mul(c, b, e)
            add(e, a, c)
            sub(a, a, c)
            sq(b, a)
            sub(c, d, f)
            mul(a, c, A24)
            add(a, a, d)
            mul(c, c, a)
            mul(a, d, f)
            mul(d, b, x)
            sq(b, e)
            sel25519(a, b, r)
            sel25519(c, d, r)
        }
        val invC = inv25519(c)
        val result = LongArray(16)
        mul(result, a, invC)
        return pack25519(result)
    }

    /** Returns true if all bytes are zero (low-order Curve25519 point). */
    fun isAllZero(secret: ByteArray): Boolean {
        var acc = 0
        for (b in secret) acc = acc or (b.toInt() and 0xFF)
        return acc == 0
    }

    private fun clampScalar(sk: ByteArray) {
        sk[0] = (sk[0].toInt() and 248).toByte()
        sk[31] = (sk[31].toInt() and 127).toByte()
        sk[31] = (sk[31].toInt() or 64).toByte()
    }

    private fun sel25519(p: LongArray, q: LongArray, b: Int) {
        val mask = -(b.toLong())
        for (i in 0 until 16) {
            val t = mask and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun car25519(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += (1L shl 16)
            val c = o[i] shr 16
            o[(i + 1) * (if (i < 15) 1 else 0)] += c - 1L + 37L * (c - 1L) * (if (i == 15) 1L else 0L)
            o[i] -= c shl 16
        }
    }

    private fun unpack25519(n: ByteArray): LongArray {
        val o = LongArray(16)
        for (i in 0 until 16) {
            o[i] = (n[2 * i].toLong() and 0xFFL) + ((n[2 * i + 1].toLong() and 0xFFL) shl 8)
        }
        o[15] = o[15] and 0x7FFFL
        return o
    }

    private fun pack25519(n: LongArray): ByteArray {
        val t = n.copyOf()
        car25519(t)
        car25519(t)
        car25519(t)
        val m = LongArray(16)
        repeat(2) {
            m[0] = t[0] - 0xFFEDL
            for (i in 1 until 15) {
                m[i] = t[i] - 0xFFFFL - ((m[i - 1] ushr 16) and 1L)
                m[i - 1] = m[i - 1] and 0xFFFFL
            }
            m[15] = t[15] - 0x7FFFL - ((m[14] ushr 16) and 1L)
            val b = ((m[15] ushr 16) and 1L).toInt()
            m[14] = m[14] and 0xFFFFL
            sel25519(t, m, 1 - b)
        }
        val o = ByteArray(32)
        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xFFL).toByte()
            o[2 * i + 1] = ((t[i] ushr 8) and 0xFFL).toByte()
        }
        return o
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] + b[i]
    }

    private fun sub(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] - b[i]
    }

    private fun mul(o: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(31)
        for (i in 0 until 16) {
            for (j in 0 until 16) {
                t[i + j] += a[i] * b[j]
            }
        }
        for (i in 0 until 15) t[i] += 38L * t[i + 16]
        for (i in 0 until 16) o[i] = t[i]
        car25519(o)
        car25519(o)
    }

    private fun sq(o: LongArray, a: LongArray) = mul(o, a, a)

    private fun inv25519(i: LongArray): LongArray {
        val c = i.copyOf()
        for (a in 253 downTo 0) {
            sq(c, c)
            if (a != 2 && a != 4) mul(c, c, i)
        }
        return c
    }
}

/** RFC 8032 pure Ed25519 signing and verification using extended Edwards coordinates. */
object Ed25519 {
    const val SEED_SIZE = 32
    const val PUBLIC_KEY_SIZE = 32
    const val SIGNATURE_SIZE = 64

    private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L = BigInteger("1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16)
    private val D = BigInteger("52036cee2b6ffe738cc740797779e89800700a4d4141d8ab75eb4dca135978a3", 16)
    private val SQRT_M1 = BigInteger("2b8324804fc1df0b2b4d00993dfbd7a72f431806ad2fe478c4ee1b274a0ea0b0", 16)
    private val BX = BigInteger("216936d3cd6e53fec0a4e231fdd6dc5c692cc7609525a7b2c9562d608f25d51a", 16)
    private val BY = BigInteger("6666666666666666666666666666666666666666666666666666666666666658", 16)
    private val P_PLUS_3_DIV_8 = P.add(BigInteger.valueOf(3)).shiftRight(3)
    private val P_MINUS_2 = P.subtract(BigInteger.valueOf(2))

    private class ExtPoint(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val BASE = ExtPoint(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P))

    fun generateSeed(): ByteArray = CryptoPrimitives.randomBytes(SEED_SIZE)

    fun publicFromSeed(seed: ByteArray): ByteArray {
        require(seed.size == SEED_SIZE) { "Ed25519 seed must be 32 bytes" }
        val h = CryptoPrimitives.sha512(seed)
        val a = clampScalar(h.copyOfRange(0, 32))
        return encodePoint(scalarMult(BASE, a))
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == SEED_SIZE) { "Ed25519 seed must be 32 bytes" }
        val h = CryptoPrimitives.sha512(seed)
        val a = clampScalar(h.copyOfRange(0, 32))
        val prefix = h.copyOfRange(32, 64)
        val aPub = encodePoint(scalarMult(BASE, a))

        val rHash = CryptoPrimitives.sha512(CryptoPrimitives.concat(prefix, message))
        val r = bytesLeToBigInt(rHash).mod(L)
        val rEnc = encodePoint(scalarMult(BASE, r))

        val kHash = CryptoPrimitives.sha512(CryptoPrimitives.concat(rEnc, aPub, message))
        val k = bytesLeToBigInt(kHash).mod(L)
        val s = r.add(k.multiply(a)).mod(L)
        return CryptoPrimitives.concat(rEnc, bigIntToBytesLe(s, 32))
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE || signature.size != SIGNATURE_SIZE) return false
        val rEnc = signature.copyOfRange(0, 32)
        val sBytes = signature.copyOfRange(32, 64)
        val s = bytesLeToBigInt(sBytes)
        if (s >= L) return false
        val aPoint = decodePoint(publicKey) ?: return false
        val rPoint = decodePoint(rEnc) ?: return false

        val kHash = CryptoPrimitives.sha512(CryptoPrimitives.concat(rEnc, publicKey, message))
        val k = bytesLeToBigInt(kHash).mod(L)

        val lhs = scalarMult(BASE, s)
        val rhs = addPoints(rPoint, scalarMult(aPoint, k))
        return CryptoPrimitives.constantTimeEquals(encodePoint(lhs), encodePoint(rhs))
    }

    private fun clampScalar(bytes: ByteArray): BigInteger {
        bytes[0] = (bytes[0].toInt() and 248).toByte()
        bytes[31] = (bytes[31].toInt() and 127).toByte()
        bytes[31] = (bytes[31].toInt() or 64).toByte()
        return bytesLeToBigInt(bytes)
    }

    private fun modP(v: BigInteger): BigInteger {
        val r = v.mod(P)
        return if (r.signum() < 0) r.add(P) else r
    }

    private fun addPoints(p1: ExtPoint, p2: ExtPoint): ExtPoint {
        val a = modP(p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)))
        val b = modP(p1.y.add(p1.x).multiply(p2.y.add(p2.x)))
        val c = modP(p1.t.multiply(BigInteger.valueOf(2)).multiply(D).multiply(p2.t))
        val d = modP(p1.z.multiply(BigInteger.valueOf(2)).multiply(p2.z))
        val e = modP(b.subtract(a))
        val f = modP(d.subtract(c))
        val g = modP(d.add(c))
        val h = modP(b.add(a))
        return ExtPoint(modP(e.multiply(f)), modP(g.multiply(h)), modP(f.multiply(g)), modP(e.multiply(h)))
    }

    private fun scalarMult(point: ExtPoint, scalar: BigInteger): ExtPoint {
        var result = IDENTITY
        var addend = point
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) result = addPoints(result, addend)
            addend = addPoints(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun encodePoint(pt: ExtPoint): ByteArray {
        val zInv = pt.z.modPow(P_MINUS_2, P)
        val x = modP(pt.x.multiply(zInv))
        val y = modP(pt.y.multiply(zInv))
        val out = bigIntToBytesLe(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decodePoint(enc: ByteArray): ExtPoint? {
        if (enc.size != 32) return null
        val sign = (enc[31].toInt() ushr 7) and 1
        val copy = enc.copyOf()
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = bytesLeToBigInt(copy)
        if (y >= P) return null
        val y2 = modP(y.multiply(y))
        val num = modP(y2.subtract(BigInteger.ONE))
        val den = modP(D.multiply(y2).add(BigInteger.ONE))
        val denInv = den.modPow(P_MINUS_2, P)
        val x2 = modP(num.multiply(denInv))
        if (x2.signum() == 0) {
            return if (sign == 1) null else ExtPoint(BigInteger.ZERO, y, BigInteger.ONE, BigInteger.ZERO)
        }
        var x = x2.modPow(P_PLUS_3_DIV_8, P)
        if (modP(x.multiply(x)) != x2) {
            x = modP(x.multiply(SQRT_M1))
        }
        if (modP(x.multiply(x)) != x2) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
        return ExtPoint(x, y, BigInteger.ONE, modP(x.multiply(y)))
    }

    private fun bytesLeToBigInt(le: ByteArray): BigInteger {
        val be = ByteArray(le.size)
        for (i in le.indices) be[le.size - 1 - i] = le[i]
        return BigInteger(1, be)
    }

    private fun bigIntToBytesLe(v: BigInteger, length: Int): ByteArray {
        val out = ByteArray(length)
        val be = v.toByteArray()
        for (i in 0 until length) {
            val idx = be.size - 1 - i
            out[i] = if (idx >= 0) be[idx] else 0
        }
        return out
    }
}

/** RFC 7693 BLAKE2b (supports arbitrary output length 1..64 bytes). */
object Blake2b {
    private val IV = longArrayOf(
        0x6a09e667f3bcc908L, -0x4498517a7b3558c5L, // 0xbb67ae8584caa73b
        0x3c6ef372fe94f82bL, -0x5ab00ac5a0e2c90fL, // 0xa54ff53a5f1d36f1
        0x510e527fade682d1L, -0x64fa9773d4c193e1L, // 0x9b05688c2b3e6c1f
        0x1f83d9abfb41bd6bL, 0x5be0cd19137e2179L
    )

    private val SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3)
    )

    fun hash(input: ByteArray, outLen: Int = 64): ByteArray {
        require(outLen in 1..64)
        val h = IV.copyOf()
        h[0] = h[0] xor (0x01010000L or outLen.toLong())

        var pos = 0
        var bytesCompressed = 0L
        val block = ByteArray(128)
        while (input.size - pos > 128) {
            System.arraycopy(input, pos, block, 0, 128)
            bytesCompressed += 128L
            compress(h, block, bytesCompressed, false)
            pos += 128
        }
        val rem = input.size - pos
        block.fill(0)
        if (rem > 0) System.arraycopy(input, pos, block, 0, rem)
        bytesCompressed += rem.toLong()
        compress(h, block, bytesCompressed, true)

        val out = ByteArray(64)
        for (i in 0 until 8) CryptoPrimitives.writeLongLe(out, i * 8, h[i])
        return out.copyOf(outLen)
    }

    private fun rotr64(x: Long, n: Int): Long = (x ushr n) or (x shl (64 - n))

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] = v[a] + v[b] + x
        v[d] = rotr64(v[d] xor v[a], 32)
        v[c] = v[c] + v[d]
        v[b] = rotr64(v[b] xor v[c], 24)
        v[a] = v[a] + v[b] + y
        v[d] = rotr64(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = rotr64(v[b] xor v[c], 63)
    }

    private fun compress(h: LongArray, block: ByteArray, t: Long, last: Boolean) {
        val m = LongArray(16) { CryptoPrimitives.readLongLe(block, it * 8) }
        val v = LongArray(16)
        System.arraycopy(h, 0, v, 0, 8)
        System.arraycopy(IV, 0, v, 8, 8)
        v[12] = v[12] xor t
        if (last) v[14] = v[14].inv()

        for (i in 0 until 12) {
            val s = SIGMA[i]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
    }
}

/**
 * RFC 9106 Argon2id (type = 2, version = 0x13) for password-protected encrypted backups.
 * Default mobile-safe settings: 16 MiB RAM, 2 iterations, 1 lane.
 */
object Argon2id {
    const val DEFAULT_MEMORY_KIB = 16_384
    const val DEFAULT_ITERATIONS = 2
    const val DEFAULT_PARALLELISM = 1
    private const val VERSION = 0x13
    private const val TYPE_ID = 2
    private const val BLOCK_LONGS = 128 // 1024 bytes

    fun deriveKey(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int = DEFAULT_MEMORY_KIB,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM,
        outputLength: Int = 32
    ): ByteArray {
        require(parallelism == 1) { "Single-lane Argon2id supported" }
        require(memoryKiB >= 8 * parallelism)
        require(iterations >= 1)
        require(outputLength >= 4)

        val segmentLength = memoryKiB / (4 * parallelism)
        val laneLength = segmentLength * 4
        val memoryBlocks = laneLength * parallelism

        // Initial hash H0 (RFC 9106 §3.2)
        val initBuf = ByteBuffer.allocate(24 + 4 + password.size + 4 + salt.size + 4 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        initBuf.putInt(parallelism)
        initBuf.putInt(outputLength)
        initBuf.putInt(memoryKiB)
        initBuf.putInt(iterations)
        initBuf.putInt(VERSION)
        initBuf.putInt(TYPE_ID)
        initBuf.putInt(password.size)
        initBuf.put(password)
        initBuf.putInt(salt.size)
        initBuf.put(salt)
        initBuf.putInt(0) // secret length
        initBuf.putInt(0) // associated data length
        val h0 = Blake2b.hash(initBuf.array(), 64)

        // Memory matrix: memoryBlocks x 1024 bytes stored as LongArray
        val mem = Array(memoryBlocks) { LongArray(BLOCK_LONGS) }
        fillInitialBlock(mem[0], h0, 0, 0)
        fillInitialBlock(mem[1], h0, 1, 0)
        CryptoPrimitives.wipe(h0)

        val addrBlock = LongArray(BLOCK_LONGS)
        val zeroBlock = LongArray(BLOCK_LONGS)
        val inputBlock = LongArray(BLOCK_LONGS)

        for (pass in 0 until iterations) {
            for (slice in 0 until 4) {
                val dataIndependent = (pass == 0 && slice < 2)
                var addrCounter = 0L
                val startIndex = if (pass == 0 && slice == 0) 2 else 0
                for (index in startIndex until segmentLength) {
                    val currOffset = slice * segmentLength + index
                    val prevOffset = if (currOffset == 0) laneLength - 1 else currOffset - 1

                    if (dataIndependent && (index == startIndex || index % 128 == 0)) {
                        addrCounter++
                        inputBlock.fill(0)
                        inputBlock[0] = pass.toLong()
                        inputBlock[1] = 0L // lane
                        inputBlock[2] = slice.toLong()
                        inputBlock[3] = memoryBlocks.toLong()
                        inputBlock[4] = iterations.toLong()
                        inputBlock[5] = TYPE_ID.toLong()
                        inputBlock[6] = addrCounter
                        fillBlock(zeroBlock, inputBlock, addrBlock, false)
                        fillBlock(zeroBlock, addrBlock, addrBlock, false)
                    }

                    val pseudoRand: Long = if (dataIndependent) {
                        addrBlock[index % 128]
                    } else {
                        mem[prevOffset][0]
                    }
                    val j1 = pseudoRand and 0xFFFFFFFFL
                    val refAreaSize = when {
                        pass == 0 && slice == 0 -> index - 1
                        pass == 0 -> slice * segmentLength + index - 1
                        else -> laneLength - segmentLength + index - 1
                    }
                    val relPos = computeRelativePosition(j1, refAreaSize)
                    val startPos = if (pass != 0 && slice != 3) (slice + 1) * segmentLength else 0
                    val refOffset = (startPos + relPos) % laneLength

                    fillBlock(mem[prevOffset], mem[refOffset], mem[currOffset], pass != 0)
                }
            }
        }

        val lastBlockBytes = ByteArray(1024)
        val last = mem[laneLength - 1]
        for (i in 0 until BLOCK_LONGS) CryptoPrimitives.writeLongLe(lastBlockBytes, i * 8, last[i])
        return blake2bLong(lastBlockBytes, outputLength)
    }

    private fun computeRelativePosition(j1: Long, refAreaSize: Int): Int {
        var x = (j1 * j1) ushr 32
        x = (refAreaSize.toLong() * x) ushr 32
        return refAreaSize - 1 - x.toInt()
    }

    private fun fillInitialBlock(dest: LongArray, h0: ByteArray, index: Int, lane: Int) {
        val seed = ByteArray(72)
        System.arraycopy(h0, 0, seed, 0, 64)
        CryptoPrimitives.writeIntLe(seed, 64, index)
        CryptoPrimitives.writeIntLe(seed, 68, lane)
        val bytes = blake2bLong(seed, 1024)
        for (i in 0 until BLOCK_LONGS) dest[i] = CryptoPrimitives.readLongLe(bytes, i * 8)
    }

    private fun blake2bLong(input: ByteArray, outLen: Int): ByteArray {
        val leLen = ByteArray(4)
        CryptoPrimitives.writeIntLe(leLen, 0, outLen)
        val firstInput = CryptoPrimitives.concat(leLen, input)
        if (outLen <= 64) return Blake2b.hash(firstInput, outLen)

        val out = ByteArray(outLen)
        var v = Blake2b.hash(firstInput, 64)
        System.arraycopy(v, 0, out, 0, 32)
        var off = 32
        while (outLen - off > 64) {
            v = Blake2b.hash(v, 64)
            System.arraycopy(v, 0, out, off, 32)
            off += 32
        }
        val tail = Blake2b.hash(v, outLen - off)
        System.arraycopy(tail, 0, out, off, tail.size)
        return out
    }

    private fun fBlaMka(x: Long, y: Long): Long {
        val m = 0xFFFFFFFFL
        return x + y + 2L * (x and m) * (y and m)
    }

    private fun rotr64(x: Long, n: Int): Long = (x ushr n) or (x shl (64 - n))

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int) {
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr64(v[d] xor v[a], 32)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr64(v[b] xor v[c], 24)
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr64(v[d] xor v[a], 16)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr64(v[b] xor v[c], 63)
    }

    private fun permuteBlock(r: LongArray) {
        val t = LongArray(16)
        // Rows: 8 groups of 16 longs (128 bytes each)
        for (i in 0 until 8) {
            val base = i * 16
            System.arraycopy(r, base, t, 0, 16)
            g(t, 0, 4, 8, 12); g(t, 1, 5, 9, 13); g(t, 2, 6, 10, 14); g(t, 3, 7, 11, 15)
            g(t, 0, 5, 10, 15); g(t, 1, 6, 11, 12); g(t, 2, 7, 8, 13); g(t, 3, 4, 9, 14)
            System.arraycopy(t, 0, r, base, 16)
        }
        // Columns: 8 groups of 2 consecutive longs spaced by 16
        for (i in 0 until 8) {
            for (j in 0 until 8) {
                t[j * 2] = r[j * 16 + i * 2]
                t[j * 2 + 1] = r[j * 16 + i * 2 + 1]
            }
            g(t, 0, 4, 8, 12); g(t, 1, 5, 9, 13); g(t, 2, 6, 10, 14); g(t, 3, 7, 11, 15)
            g(t, 0, 5, 10, 15); g(t, 1, 6, 11, 12); g(t, 2, 7, 8, 13); g(t, 3, 4, 9, 14)
            for (j in 0 until 8) {
                r[j * 16 + i * 2] = t[j * 2]
                r[j * 16 + i * 2 + 1] = t[j * 2 + 1]
            }
        }
    }

    private fun fillBlock(prev: LongArray, ref: LongArray, next: LongArray, xorWithOld: Boolean) {
        val r = LongArray(BLOCK_LONGS)
        val z = LongArray(BLOCK_LONGS)
        for (i in 0 until BLOCK_LONGS) {
            r[i] = ref[i] xor prev[i]
            z[i] = r[i]
        }
        permuteBlock(z)
        for (i in 0 until BLOCK_LONGS) {
            next[i] = if (xorWithOld) next[i] xor r[i] xor z[i] else r[i] xor z[i]
        }
    }
}
