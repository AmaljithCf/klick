package app.klick.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

internal data class RadioOutputRoute(val device: AudioDeviceInfo? = null, val callAudio: Boolean = false) {
    val volumeStream: Int get() = if (callAudio) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC

    fun attributes(contentType: Int): AudioAttributes = AudioAttributes.Builder()
        .setUsage(if (callAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
        .setContentType(contentType)
        .build()
}

enum class RadioSoundPack(val label: String, val subtitle: String) {
    MOTOROLA_TPT("Nextel / Motorola Chirp", "Classic triple-pulse 1800 Hz talk permit & chirp"),
    APOLLO_QUINDAR("Apollo Quindar Beep", "Authentic NASA 2525 Hz / 2475 Hz S-band tones"),
    FRS_ROGER("Classic Walkie-Talkie", "FRS/GMRS PTT click, roger beep & FM squelch tail"),
    VHF_SQUELCH("Tactical VHF Squelch", "Analog field radio carrier pop & kshh-t tail only"),
    DISPATCH_MDC("Dispatch Data Burst", "Brief 1200/1800 Hz FSK burst & repeater tail"),
    RETRO_8BIT("Retro 8-Bit", "Chiptune square-wave alerts"),
    SILENT("Off", "No radio cues");

    companion object {
        fun fromStored(name: String?): RadioSoundPack {
            if (name == "CLASSIC_RADIO") return FRS_ROGER
            return entries.firstOrNull { it.name == name } ?: FRS_ROGER
        }
    }
}

enum class RadioCueType {
    PTT_START,
    PTT_END,
    INCOMING,
    ACK
}

/**
 * Zero-asset procedural DSP synthesizer for authentic two-way radio cues.
 *
 * Acoustic modelling:
 *  - **Band-pass FM discriminator noise** (2nd-order RBJ biquad, ~550–3400 Hz) with carrier
 *    transient pop and steep muting-gate closure snap ("kshh-t" squelch tail).
 *  - **Speaker-band soft saturation** (`tanh`) so Motorola/FRS tones carry subtle handset bite.
 *  - **Exact real-world frequencies & timings:**
 *      - Nextel/Motorola TPT: 1800 Hz triple pulse (30 / 18 / 30 / 18 / 40 ms)
 *      - NASA Apollo Quindar: 2525 Hz intro (250 ms) & 2475 Hz outro (250 ms)
 *      - MDC-inspired FSK burst: rapid phase-continuous 1200 / 1800 Hz preamble
 *  - Independent [squelchTailEnabled] and [rogerBeepEnabled] toggles let users combine or isolate
 *    squelch tails and roger beeps without losing their selected pack.
 */
class RadioSoundEngine(
    initialPack: RadioSoundPack = RadioSoundPack.FRS_ROGER,
    initialSquelchTail: Boolean = true,
    initialRogerBeep: Boolean = true
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Klick-Sfx").apply { isDaemon = true }
    }
    private val rng = Random(42L)

    @Volatile var soundPack: RadioSoundPack = initialPack
    @Volatile var squelchTailEnabled: Boolean = initialSquelchTail
    @Volatile var rogerBeepEnabled: Boolean = initialRogerBeep
    @Volatile internal var outputRoute = RadioOutputRoute()

    private val cacheLock = Any()
    private val cache = mutableMapOf<String, ShortArray>()

    init {
        // Synthesize the default cues up front so the first PTT press never pays for DSP work.
        prewarm()
    }

    fun prewarm(
        pack: RadioSoundPack = soundPack,
        squelchTail: Boolean = squelchTailEnabled,
        rogerBeep: Boolean = rogerBeepEnabled
    ) {
        if (pack == RadioSoundPack.SILENT) return
        for (cue in RadioCueType.entries) {
            try {
                getOrSynthesize(pack, cue, squelchTail, rogerBeep)
            } catch (_: Exception) {
            }
        }
    }

    fun playPttStart() = playCue(RadioCueType.PTT_START)
    fun playPttEnd() = playCue(RadioCueType.PTT_END)
    fun playIncoming() = playCue(RadioCueType.INCOMING)
    fun playAck() = playCue(RadioCueType.ACK)

    fun playCue(
        cue: RadioCueType,
        pack: RadioSoundPack = soundPack,
        squelchTail: Boolean = squelchTailEnabled,
        rogerBeep: Boolean = rogerBeepEnabled
    ) {
        if (pack == RadioSoundPack.SILENT) return
        val pcm = getOrSynthesize(pack, cue, squelchTail, rogerBeep)
        if (pcm.isNotEmpty()) playPcm(pcm)
    }

    fun release() {
        executor.shutdownNow()
    }

    private fun getOrSynthesize(
        pack: RadioSoundPack,
        cue: RadioCueType,
        squelchTail: Boolean,
        rogerBeep: Boolean
    ): ShortArray {
        val key = "${pack.name}|${cue.name}|$squelchTail|$rogerBeep"
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val built = balanceLevel(synthesize(pack, cue, squelchTail, rogerBeep))
        synchronized(cacheLock) {
            cache[key] = built
        }
        return built
    }

    private fun synthesize(
        pack: RadioSoundPack,
        cue: RadioCueType,
        squelchTail: Boolean,
        rogerBeep: Boolean
    ): ShortArray = when (pack) {
        RadioSoundPack.MOTOROLA_TPT -> synthesizeMotorola(cue, squelchTail, rogerBeep)
        RadioSoundPack.APOLLO_QUINDAR -> synthesizeQuindar(cue, squelchTail, rogerBeep)
        RadioSoundPack.FRS_ROGER -> synthesizeFrs(cue, squelchTail, rogerBeep)
        RadioSoundPack.VHF_SQUELCH -> synthesizeVhfSquelch(cue, squelchTail, rogerBeep)
        RadioSoundPack.DISPATCH_MDC -> synthesizeDispatchMdc(cue, squelchTail, rogerBeep)
        RadioSoundPack.RETRO_8BIT -> synthesizeRetro(cue, squelchTail, rogerBeep)
        RadioSoundPack.SILENT -> ShortArray(0)
    }

    // ---- 1. Nextel / Motorola iDEN Trunked Talk Permit Tone (TPT) ----

    private fun synthesizeMotorola(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            if (squelchTail) mechanicalClick(0.38f) else ShortArray(0),
            if (rogerBeep) concat(
                radioTone(1800.0, 28, 0.44f, drive = 1.6),
                silence(18),
                radioTone(1800.0, 28, 0.46f, drive = 1.6),
                silence(18),
                radioTone(1800.0, 42, 0.50f, drive = 1.6)
            ) else ShortArray(0),
            if (squelchTail) concat(silence(8), fmSquelchOpen(26, 0.14f)) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            if (squelchTail) fmSquelchTail(55, 0.16f, centerHz = 1750.0, q = 0.85, snapClose = true) else ShortArray(0),
            if (rogerBeep) concat(
                silence(10),
                radioTone(1800.0, 32, 0.38f, drive = 1.4),
                silence(20),
                radioTone(1440.0, 56, 0.40f, drive = 1.3)
            ) else ShortArray(0),
            if (squelchTail) concat(silence(8), fmSquelchTail(42, 0.14f, centerHz = 1600.0, q = 0.9, snapClose = true)) else ShortArray(0)
        )
        RadioCueType.INCOMING -> concat(
            if (squelchTail) fmSquelchOpen(28, 0.15f) else ShortArray(0),
            radioTone(1800.0, 24, 0.40f, drive = 1.5),
            silence(14),
            radioTone(2250.0, 32, 0.44f, drive = 1.5)
        )
        RadioCueType.ACK -> concat(
            radioTone(1560.0, 22, 0.28f, drive = 1.2),
            silence(14),
            radioTone(2080.0, 38, 0.30f, drive = 1.2)
        )
    }

    // ---- 2. NASA Apollo Quindar S-Band Tones (2525 Hz intro / 2475 Hz outro) ----

    private fun synthesizeQuindar(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            if (rogerBeep) pureTone(2525.0, 235, 0.36f, edgeMs = 8) else ShortArray(0),
            if (squelchTail) concat(silence(6), fmSquelchOpen(40, 0.08f, centerHz = 1350.0, q = 1.1)) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            if (squelchTail) fmSquelchTail(48, 0.09f, centerHz = 1300.0, q = 1.1, snapClose = false) else ShortArray(0),
            if (rogerBeep) pureTone(2475.0, 235, 0.36f, edgeMs = 8) else ShortArray(0),
            if (squelchTail) fmSquelchTail(72, 0.10f, centerHz = 1400.0, q = 1.0, snapClose = true) else ShortArray(0)
        )
        RadioCueType.INCOMING -> concat(
            if (squelchTail) fmSquelchOpen(34, 0.09f, centerHz = 1350.0, q = 1.1) else ShortArray(0),
            pureTone(2525.0, 140, 0.32f, edgeMs = 8)
        )
        RadioCueType.ACK -> concat(
            pureTone(2525.0, 65, 0.24f, edgeMs = 6),
            silence(20),
            pureTone(2475.0, 65, 0.24f, edgeMs = 6)
        )
    }

    // ---- 3. Classic FRS / GMRS / PMR446 Walkie-Talkie ----

    private fun synthesizeFrs(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            mechanicalClick(0.45f),
            silence(10),
            if (squelchTail) fmSquelchOpen(36, 0.18f, centerHz = 1650.0, q = 0.78) else ShortArray(0),
            if (rogerBeep) concat(
                silence(8),
                radioTone(1800.0, 34, 0.36f, drive = 1.25),
                silence(18),
                radioTone(1800.0, 38, 0.40f, drive = 1.25)
            ) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            if (squelchTail) fmSquelchTail(46, 0.17f, centerHz = 1700.0, q = 0.75, snapClose = false) else ShortArray(0),
            if (rogerBeep) concat(
                radioTone(1600.0, 42, 0.40f, drive = 1.3),
                radioTone(1150.0, 82, 0.44f, drive = 1.3)
            ) else ShortArray(0),
            if (squelchTail) fmSquelchTail(115, 0.24f, centerHz = 1600.0, q = 0.80, snapClose = true) else ShortArray(0),
            mechanicalClick(0.28f)
        )
        RadioCueType.INCOMING -> concat(
            if (squelchTail) fmSquelchOpen(42, 0.20f, centerHz = 1680.0, q = 0.78) else ShortArray(0),
            radioTone(1250.0, 30, 0.38f, drive = 1.25),
            silence(16),
            radioTone(1850.0, 44, 0.42f, drive = 1.25)
        )
        RadioCueType.ACK -> concat(
            radioTone(1480.0, 30, 0.28f, drive = 1.15),
            silence(16),
            radioTone(1975.0, 46, 0.30f, drive = 1.15)
        )
    }

    // ---- 4. Tactical VHF / UHF Analog Field Radio (Pure Squelch Tail) ----

    private fun synthesizeVhfSquelch(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            mechanicalClick(0.58f),
            silence(8),
            carrierPop(0.42f),
            if (squelchTail) fmSquelchOpen(54, 0.24f, centerHz = 1550.0, q = 0.72) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            // Authentic analog VHF/UHF FM "kshhh-t" squelch tail with abrupt gate closure
            if (squelchTail) fmSquelchTail(195, 0.30f, centerHz = 1580.0, q = 0.72, snapClose = true) else ShortArray(0),
            mechanicalClick(0.32f)
        )
        RadioCueType.INCOMING -> concat(
            carrierPop(0.36f),
            if (squelchTail) fmSquelchOpen(68, 0.26f, centerHz = 1600.0, q = 0.75) else ShortArray(0)
        )
        RadioCueType.ACK -> concat(
            mechanicalClick(0.40f),
            silence(12),
            if (squelchTail) fmSquelchTail(48, 0.16f, centerHz = 1850.0, q = 0.9, snapClose = true) else pureTone(1500.0, 28, 0.18f, edgeMs = 4)
        )
    }

    // ---- 5. Dispatch MDC-Inspired FSK Data Burst ----

    private fun synthesizeDispatchMdc(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            mechanicalClick(0.35f),
            if (rogerBeep) fskDataBurst(bits = "101100101011", baud = 1200.0, gain = 0.32f) else ShortArray(0),
            if (squelchTail) fmSquelchOpen(30, 0.14f, centerHz = 1650.0, q = 0.85) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            if (rogerBeep) fskDataBurst(bits = "10101100101101", baud = 1200.0, gain = 0.34f) else ShortArray(0),
            if (squelchTail) fmSquelchTail(125, 0.22f, centerHz = 1620.0, q = 0.80, snapClose = true) else ShortArray(0),
            mechanicalClick(0.25f)
        )
        RadioCueType.INCOMING -> concat(
            if (squelchTail) fmSquelchOpen(28, 0.15f, centerHz = 1650.0, q = 0.85) else ShortArray(0),
            fskDataBurst(bits = "1101001011", baud = 1200.0, gain = 0.28f)
        )
        RadioCueType.ACK -> concat(
            radioTone(1900.0, 22, 0.24f, drive = 1.2),
            silence(12),
            radioTone(1900.0, 22, 0.26f, drive = 1.2)
        )
    }

    // ---- 6. Retro 8-Bit Chiptune ----

    private fun synthesizeRetro(cue: RadioCueType, squelchTail: Boolean, rogerBeep: Boolean): ShortArray = when (cue) {
        RadioCueType.PTT_START -> concat(
            if (rogerBeep) concat(
                squareTone(523.25, 32, 0.20f),
                squareTone(659.25, 32, 0.22f),
                squareTone(783.99, 50, 0.24f)
            ) else ShortArray(0),
            if (squelchTail) bitCrushedSquelch(28, 0.08f) else ShortArray(0)
        )
        RadioCueType.PTT_END -> concat(
            if (rogerBeep) concat(
                squareTone(783.99, 30, 0.20f),
                squareTone(587.33, 30, 0.18f),
                squareTone(493.88, 54, 0.17f)
            ) else ShortArray(0),
            if (squelchTail) bitCrushedSquelch(64, 0.12f) else ShortArray(0)
        )
        RadioCueType.INCOMING -> concat(
            squareTone(987.77, 44, 0.20f),
            squareTone(1318.51, 90, 0.22f)
        )
        RadioCueType.ACK -> concat(
            squareTone(880.0, 24, 0.17f),
            silence(12),
            squareTone(1174.66, 36, 0.19f)
        )
    }

    // ---- Audio Playback ----

    private fun playPcm(pcm: ShortArray) {
        try {
            executor.execute {
                var track: AudioTrack? = null
                try {
                    val route = outputRoute
                    val format = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                    track = AudioTrack.Builder()
                        .setAudioAttributes(route.attributes(AudioAttributes.CONTENT_TYPE_SONIFICATION))
                        .setAudioFormat(format)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(pcm.size * 2)
                        .build()
                    route.device?.let { track.setPreferredDevice(it) }
                    val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    if (written > 0) {
                        track.play()
                        val deadline = SystemClock.elapsedRealtime() + written * 1000L / SAMPLE_RATE + 600L
                        while (track.playbackHeadPosition < written && SystemClock.elapsedRealtime() < deadline) {
                            Thread.sleep(8L)
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: IllegalStateException) {
                    android.util.Log.w("Klick", "Radio cue playback unavailable", e)
                } finally {
                    track?.release()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun balanceLevel(pcm: ShortArray): ShortArray {
        if (pcm.isEmpty()) return pcm
        val window = minOf(SAMPLE_RATE / 50, pcm.size)
        var energy = 0L
        var loudest = 0L
        var peak = 0
        for (i in pcm.indices) {
            val sample = pcm[i].toInt()
            peak = maxOf(peak, abs(sample))
            energy += sample.toLong() * sample
            if (i >= window) {
                val old = pcm[i - window].toLong()
                energy -= old * old
            }
            if (i >= window - 1) loudest = maxOf(loudest, energy)
        }
        if (peak == 0) return pcm
        val level = sqrt(loudest.toDouble() / window)
        val gain = minOf(0.16 * Short.MAX_VALUE / level, 0.42 * Short.MAX_VALUE / peak, 1.35)
        for (i in pcm.indices) pcm[i] = (pcm[i] * gain).roundToInt().toShort()
        return pcm
    }

    // ---- DSP Primitives ----

    /** Smooth raised-cosine pure sine tone (used for authentic NASA Quindar tones). */
    private fun pureTone(freqHz: Double, durationMs: Int, gain: Float, edgeMs: Int = 6): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(n)
        val edge = minOf(n / 3, (SAMPLE_RATE * edgeMs) / 1000).coerceAtLeast(1)
        for (i in 0 until n) {
            val env = when {
                i < edge -> 0.5 * (1.0 - cos(PI * i / edge))
                i >= n - edge -> 0.5 * (1.0 - cos(PI * (n - 1 - i) / edge))
                else -> 1.0
            }
            val s = sin(2.0 * PI * freqHz * i / SAMPLE_RATE) * gain * env
            out[i] = toPcm16(s)
        }
        return out
    }

    /** Sine tone with subtle soft-clipping saturation to evoke a small handheld radio speaker. */
    private fun radioTone(freqHz: Double, durationMs: Int, gain: Float, drive: Double = 1.3): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(n)
        val attack = minOf(n / 6, 48).coerceAtLeast(1)
        val release = minOf(n / 4, 88).coerceAtLeast(1)
        val norm = tanh(drive).coerceAtLeast(0.01)
        for (i in 0 until n) {
            val env = when {
                i < attack -> 0.5 * (1.0 - cos(PI * i / attack))
                i >= n - release -> 0.5 * (1.0 - cos(PI * (n - 1 - i) / release))
                else -> 1.0
            }
            val raw = sin(2.0 * PI * freqHz * i / SAMPLE_RATE)
            val shaped = tanh(raw * drive) / norm
            out[i] = toPcm16(shaped * gain * env)
        }
        return out
    }

    /**
     * Phase-continuous 1200-baud AFSK/FSK burst (1200 Hz = '1', 1800 Hz = '0') inspired by
     * classic dispatch/MDC-1200 preambles & postambles.
     */
    private fun fskDataBurst(bits: String, baud: Double, gain: Float): ShortArray {
        val samplesPerBit = (SAMPLE_RATE / baud).toInt().coerceAtLeast(2)
        val total = bits.length * samplesPerBit
        val out = ShortArray(total)
        val fade = minOf(total / 8, 48).coerceAtLeast(1)
        var phase = 0.0
        for (bIdx in bits.indices) {
            val freq = if (bits[bIdx] == '1') 1200.0 else 1800.0
            val delta = 2.0 * PI * freq / SAMPLE_RATE
            for (s in 0 until samplesPerBit) {
                val i = bIdx * samplesPerBit + s
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i >= total - fade -> (total - 1 - i).toDouble() / fade
                    else -> 1.0
                }
                phase += delta
                val shaped = tanh(sin(phase) * 1.4) / tanh(1.4)
                out[i] = toPcm16(shaped * gain * env)
            }
        }
        return out
    }

    /** Soft PTT micro-switch click (short damped high-mid impulse). */
    private fun mechanicalClick(gain: Float): ShortArray {
        val n = (SAMPLE_RATE * 10) / 1000
        val out = ShortArray(n)
        val localRng = Random(1337L)
        for (i in 0 until n) {
            val t = i.toDouble() / n
            val decay = (1.0 - t) * (1.0 - t) * (1.0 - t)
            val body = sin(2.0 * PI * 680.0 * i / SAMPLE_RATE) * 0.65
            val snap = ((localRng.nextDouble() * 2.0) - 1.0) * 0.35 * if (i < n / 3) 1.0 else 0.15
            out[i] = toPcm16((body + snap) * decay * gain)
        }
        return out
    }

    /** Subtle low-frequency FM carrier-key transient ("thump"). */
    private fun carrierPop(gain: Float): ShortArray {
        val n = (SAMPLE_RATE * 18) / 1000
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / n
            val env = (1.0 - t) * (1.0 - t)
            val thump = sin(2.0 * PI * (190.0 - 110.0 * t) * i / SAMPLE_RATE)
            out[i] = toPcm16(thump * env * gain)
        }
        return out
    }

    /** Realistic FM squelch-open hiss (quick ramp-in, light band-pass texture). */
    private fun fmSquelchOpen(
        durationMs: Int,
        gain: Float,
        centerHz: Double = 1650.0,
        q: Double = 0.78
    ): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val bp = BiquadBandPass(SAMPLE_RATE.toDouble(), centerHz, q)
        val out = ShortArray(n)
        val attack = minOf(n / 4, 42).coerceAtLeast(1)
        val tail = minOf(n / 3, 120).coerceAtLeast(1)
        for (i in 0 until n) {
            val noise = (rng.nextDouble() * 2.0) - 1.0
            val filtered = bp.process(noise)
            val env = when {
                i < attack -> i.toDouble() / attack
                i >= n - tail -> ((n - 1 - i).toDouble() / tail) * 0.65 + 0.35
                else -> 1.0
            }
            out[i] = toPcm16(tanh(filtered * 2.2) * gain * env)
        }
        return out
    }

    /**
     * Authentic FM discriminator squelch tail ("kshhh-t"):
     *  - Slight carrier-drop surge in the first 15%
     *  - Band-pass VHF static plateau (550–3400 Hz character)
     *  - Steep muting-gate closure snap at the end when [snapClose] is true
     */
    private fun fmSquelchTail(
        durationMs: Int,
        gain: Float,
        centerHz: Double = 1600.0,
        q: Double = 0.75,
        snapClose: Boolean = true
    ): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val bp = BiquadBandPass(SAMPLE_RATE.toDouble(), centerHz, q)
        val out = ShortArray(n)
        val attack = minOf(n / 12, 36).coerceAtLeast(1)
        val closeSamples = if (snapClose) minOf(n / 8, 96).coerceAtLeast(1) else minOf(n / 3, 240).coerceAtLeast(1)
        for (i in 0 until n) {
            val noise = (rng.nextDouble() * 2.0) - 1.0
            val filtered = bp.process(noise)
            val progress = i.toDouble() / n
            val env = when {
                i < attack -> i.toDouble() / attack
                i >= n - closeSamples -> {
                    val rem = (n - 1 - i).toDouble() / closeSamples
                    if (snapClose) rem * rem else rem
                }
                else -> 1.0 - 0.18 * progress
            }
            // Tiny gate-muting transient right before silence for authentic FM "t" closure
            val gateSnap = if (snapClose && i in (n - closeSamples)..(n - closeSamples + 18)) {
                sin(2.0 * PI * 420.0 * (i - (n - closeSamples)) / SAMPLE_RATE) * 0.22
            } else 0.0
            out[i] = toPcm16((tanh(filtered * 2.4) * env + gateSnap) * gain)
        }
        return out
    }

    /** Sample-and-hold lo-fi noise burst matching the Retro 8-Bit pack. */
    private fun bitCrushedSquelch(durationMs: Int, gain: Float): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(n)
        var held = 0.0
        for (i in 0 until n) {
            if (i % 6 == 0) held = (rng.nextDouble() * 2.0) - 1.0
            val env = (1.0 - i.toDouble() / n)
            out[i] = toPcm16(held * gain * env * env)
        }
        return out
    }

    private fun squareTone(freqHz: Double, durationMs: Int, gain: Float): ShortArray {
        val n = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(n)
        val period = (SAMPLE_RATE / freqHz).coerceAtLeast(2.0)
        val attack = minOf(n / 10, 24).coerceAtLeast(1)
        val release = minOf(n / 4, 80).coerceAtLeast(1)
        for (i in 0 until n) {
            val env = when {
                i < attack -> i.toFloat() / attack
                i >= n - release -> (n - 1 - i).toFloat() / release
                else -> 1f
            }
            val duty = (i % period) / period
            val sq = if (duty < 0.5) 1.0 else -1.0
            out[i] = toPcm16(sq * gain * env)
        }
        return out
    }

    private fun silence(durationMs: Int): ShortArray =
        ShortArray((SAMPLE_RATE * durationMs) / 1000)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val total = parts.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun toPcm16(value: Double): Short =
        (value * 32767.0).toInt().coerceIn(-32768, 32767).toShort()

    /** Standard RBJ cookbook 2nd-order band-pass filter for FM radio voice-band static. */
    private class BiquadBandPass(sampleRate: Double, freqHz: Double, q: Double) {
        private val b0: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        init {
            val w0 = 2.0 * PI * freqHz / sampleRate
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = alpha / a0
            b2 = -alpha / a0
            a1 = (-2.0 * cos(w0)) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Double): Double {
            val y = b0 * x + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            return y
        }
    }

    companion object {
        private const val SAMPLE_RATE = 24_000
    }
}
