package app.klick.audio

import app.klick.data.local.VoiceDropItem
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Packetized 20ms voice codec powered by **Concentus Opus** (pure portable RFC 6716 Opus):
 *  - VOIP speech optimization, 18 kbps VBR, 20ms frames (320 samples @ 16 kHz mono)
 *  - In-band Forward Error Correction (FEC) tuned for 10% intercontinental packet loss
 *  - Discontinuous Transmission (DTX) enabled for mobile battery & data savings
 *  - Built-in Opus Packet Loss Concealment (PLC) on missing packets
 *  - Pre-encoding DSP speech denoiser: 120 Hz high-pass (wind/rumble cut) + 3.8 kHz low-pass
 *    (hiss cut) + adaptive soft-knee noise suppression.
 *  - Clean 4-bit IMA-ADPCM fallback decoder for legacy saved voice drops.
 */
class VoiceCodec(
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    val bitrateBps: Int = DEFAULT_BITRATE_BPS
) : AutoCloseable {
    private val opusEnc: OpusEncoder?
    private val opusDec: OpusDecoder?
    private val adpcmEnc = ImaAdpcmState()
    private val adpcmDec = ImaAdpcmState()
    private val encodeBuf = ByteArray(MAX_OPUS_FRAME_BYTES)
    private val decodePcm = ShortArray(FRAME_SAMPLES)

    // Pre-encoding voice-band DSP filter states (strips wind rumble & high-frequency hiss)
    private val hpFilter = BiquadFilter.highPass(sampleRateHz.toDouble(), 120.0, 0.707)
    private val lpFilter = BiquadFilter.lowPass(sampleRateHz.toDouble(), 3_800.0, 0.707)
    private var noiseFloor = 0.008f

    val activeCodecByte: Byte
        get() = if (opusEnc != null) VoiceDropItem.CODEC_OPUS else VoiceDropItem.CODEC_ADPCM

    val codecDisplayName: String
        get() = if (opusEnc != null) "Opus 18 kbps · FEC + DTX" else "IMA-ADPCM"

    init {
        var enc: OpusEncoder? = null
        var dec: OpusDecoder? = null
        try {
            enc = OpusEncoder(sampleRateHz, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                bitrate = bitrateBps
                complexity = 5
                signalType = OpusSignal.OPUS_SIGNAL_VOICE
                useInbandFEC = true
                packetLossPercent = 10
                useDTX = true
                useVBR = true
            }
            dec = OpusDecoder(sampleRateHz, 1)
        } catch (e: Exception) {
            android.util.Log.w("Klick", "opus_init_fallback err=${e.message}")
            enc = null
            dec = null
        }
        opusEnc = enc
        opusDec = dec
    }

    /** Computes normalized RMS decibel level in [0f, 1f] for VAD gating and live PTT waveform. */
    fun computeLevel(pcm: ShortArray): Float {
        if (pcm.isEmpty()) return 0f
        var sum = 0.0
        for (s in pcm) {
            val v = s.toDouble() / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / pcm.size)
        val db = 20.0 * log10(rms.coerceAtLeast(1e-5))
        return ((db + 55.0) / 49.0).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Lightweight real-time DSP speech conditioner:
     * removes wind/handling rumble (<120 Hz), high-frequency hiss (>3.8 kHz),
     * and smoothly attenuates stationary background noise before Opus encoding.
     */
    fun denoiseSpeech(pcm: ShortArray): ShortArray {
        val out = ShortArray(pcm.size)
        var energySum = 0.0
        for (i in pcm.indices) {
            val f = lpFilter.process(hpFilter.process(pcm[i].toDouble()))
            val norm = f / 32768.0
            energySum += norm * norm
            out[i] = f.toInt().coerceIn(-32768, 32767).toShort()
        }
        val rms = sqrt(energySum / pcm.size.coerceAtLeast(1)).toFloat()
        // Track stationary noise floor slowly downward / gently upward
        noiseFloor = if (rms < noiseFloor) {
            noiseFloor * 0.90f + rms * 0.10f
        } else if (rms < noiseFloor * 2.2f) {
            noiseFloor * 0.992f + rms * 0.008f
        } else {
            noiseFloor
        }
        val gateThreshold = (noiseFloor * 1.9f).coerceIn(0.006f, 0.045f)
        if (rms < gateThreshold) {
            val atten = (rms / gateThreshold).coerceIn(0.18f, 1f)
            for (i in out.indices) out[i] = (out[i] * atten).toInt().toShort()
        }
        return out
    }

    /** Smooth linear cross-fade ramp between [startGain] and [endGain] to eliminate VAD clicks/pops. */
    fun applyCrossFade(pcm: ShortArray, startGain: Float, endGain: Float): ShortArray {
        if (pcm.isEmpty() || (startGain == 1f && endGain == 1f)) return pcm
        val out = ShortArray(pcm.size)
        val denom = (pcm.size - 1).coerceAtLeast(1).toFloat()
        for (i in pcm.indices) {
            val t = i / denom
            val gain = startGain + (endGain - startGain) * t
            out[i] = (pcm[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun isSilent(pcm: ShortArray): Boolean = computeLevel(pcm) < 0.14f

    /** Encodes one 20ms frame (320 PCM16 samples) with real Concentus Opus (FEC + DTX + VBR). */
    @Synchronized
    fun encode(pcm: ShortArray): Pair<Byte, ByteArray> {
        val enc = opusEnc
        if (enc != null && pcm.size == FRAME_SAMPLES) {
            try {
                val n = enc.encode(pcm, 0, FRAME_SAMPLES, encodeBuf, 0, encodeBuf.size)
                if (n > 0) {
                    return VoiceDropItem.CODEC_OPUS to encodeBuf.copyOf(n)
                }
            } catch (_: Exception) {
            }
        }
        return VoiceDropItem.CODEC_ADPCM to ImaAdpcm.encode(pcm, adpcmEnc)
    }

    /** Decodes one encoded frame back into 20ms PCM16 samples (Opus or legacy ADPCM). */
    @Synchronized
    fun decode(codec: Byte, encoded: ByteArray): ShortArray {
        if (encoded.size <= 1) return ShortArray(FRAME_SAMPLES)
        if (codec == VoiceDropItem.CODEC_OPUS) {
            val dec = opusDec
            if (dec != null) {
                try {
                    val decoded = dec.decode(encoded, 0, encoded.size, decodePcm, 0, FRAME_SAMPLES, false)
                    if (decoded > 0) return decodePcm.copyOf(decoded)
                } catch (_: Exception) {
                }
            }
        }
        return ImaAdpcm.decode(encoded, adpcmDec)
    }

    /**
     * Rebuilds the previous 20ms frame from the redundancy Opus embeds in [encoded] (in-band FEC).
     * Returns null when the packet carries no recoverable audio (or the codec is legacy ADPCM).
     */
    @Synchronized
    fun decodeFec(codec: Byte, encoded: ByteArray): ShortArray? {
        if (codec != VoiceDropItem.CODEC_OPUS || encoded.size <= 1) return null
        val dec = opusDec ?: return null
        return try {
            val decoded = dec.decode(encoded, 0, encoded.size, decodePcm, 0, FRAME_SAMPLES, true)
            if (decoded > 0) decodePcm.copyOf(decoded) else null
        } catch (_: Exception) {
            null
        }
    }

    /** Uses native Opus PLC (packet-loss concealment) to synthesize a smooth missing frame. */
    @Synchronized
    fun decodeLostFrame(): ShortArray {
        val dec = opusDec
        if (dec != null) {
            try {
                val decoded = dec.decode(null, 0, 0, decodePcm, 0, FRAME_SAMPLES, false)
                if (decoded > 0) return decodePcm.copyOf(decoded)
            } catch (_: Exception) {
            }
        }
        return ShortArray(FRAME_SAMPLES)
    }

    override fun close() = Unit

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_DURATION_MS = 20L
        const val FRAME_SAMPLES = (SAMPLE_RATE_HZ * FRAME_DURATION_MS / 1000L).toInt() // 320
        const val DEFAULT_BITRATE_BPS = 18_000
        private const val MAX_OPUS_FRAME_BYTES = 1275
    }
}

/** Direct Form II transposed biquad filter for zero-latency speech conditioning. */
private class BiquadFilter(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    companion object {
        fun highPass(sampleRate: Double, cutoffHz: Double, q: Double): BiquadFilter {
            val w0 = 2.0 * PI * cutoffHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = ((1.0 + cosW) / 2.0) / a0,
                b1 = -(1.0 + cosW) / a0,
                b2 = ((1.0 + cosW) / 2.0) / a0,
                a1 = (-2.0 * cosW) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        fun lowPass(sampleRate: Double, cutoffHz: Double, q: Double): BiquadFilter {
            val w0 = 2.0 * PI * cutoffHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = ((1.0 - cosW) / 2.0) / a0,
                b1 = (1.0 - cosW) / a0,
                b2 = ((1.0 - cosW) / 2.0) / a0,
                a1 = (-2.0 * cosW) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }
    }
}

internal data class ImaAdpcmState(var predictor: Int = 0, var stepIndex: Int = 0)

/** Legacy 4-bit IMA-ADPCM codec kept for backwards compatibility with older drops. */
internal object ImaAdpcm {
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )
    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    fun encode(pcm: ShortArray, state: ImaAdpcmState): ByteArray {
        val out = ByteArray(3 + (pcm.size + 1) / 2)
        out[0] = (state.predictor and 0xFF).toByte()
        out[1] = ((state.predictor ushr 8) and 0xFF).toByte()
        out[2] = state.stepIndex.coerceIn(0, 88).toByte()
        var outPos = 3
        var high = false
        var packed = 0
        for (sample in pcm) {
            val nibble = encodeSample(sample.toInt(), state)
            if (!high) {
                packed = nibble and 0x0F
                high = true
            } else {
                out[outPos++] = (packed or ((nibble and 0x0F) shl 4)).toByte()
                high = false
            }
        }
        if (high && outPos < out.size) out[outPos] = packed.toByte()
        return out
    }

    fun decode(encoded: ByteArray, state: ImaAdpcmState): ShortArray {
        if (encoded.size < 4) return ShortArray(VoiceCodec.FRAME_SAMPLES)
        val pred = ((encoded[1].toInt() shl 8) or (encoded[0].toInt() and 0xFF)).toShort().toInt()
        val idx = (encoded[2].toInt() and 0xFF).coerceIn(0, 88)
        state.predictor = pred
        state.stepIndex = idx
        val sampleCount = (encoded.size - 3) * 2
        val out = ShortArray(sampleCount)
        var outPos = 0
        for (i in 3 until encoded.size) {
            val b = encoded[i].toInt() and 0xFF
            out[outPos++] = decodeSample(b and 0x0F, state).toShort()
            out[outPos++] = decodeSample((b ushr 4) and 0x0F, state).toShort()
        }
        return out
    }

    private fun encodeSample(sample: Int, state: ImaAdpcmState): Int {
        var diff = sample - state.predictor
        val sign = if (diff < 0) { diff = -diff; 8 } else 0
        val step = STEP_TABLE[state.stepIndex]
        var delta = 0
        var vpdiff = step ushr 3
        if (diff >= step) { delta = delta or 4; diff -= step; vpdiff += step }
        val step2 = step ushr 1
        if (diff >= step2) { delta = delta or 2; diff -= step2; vpdiff += step2 }
        val step4 = step ushr 2
        if (diff >= step4) { delta = delta or 1; vpdiff += step4 }
        state.predictor = (state.predictor + if (sign != 0) -vpdiff else vpdiff).coerceIn(-32768, 32767)
        val nibble = delta or sign
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)
        return nibble
    }

    private fun decodeSample(nibble: Int, state: ImaAdpcmState): Int {
        val step = STEP_TABLE[state.stepIndex]
        var vpdiff = step ushr 3
        if ((nibble and 4) != 0) vpdiff += step
        if ((nibble and 2) != 0) vpdiff += step ushr 1
        if ((nibble and 1) != 0) vpdiff += step ushr 2
        state.predictor = (state.predictor + if ((nibble and 8) != 0) -vpdiff else vpdiff).coerceIn(-32768, 32767)
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble and 0x0F]).coerceIn(0, 88)
        return state.predictor
    }
}
