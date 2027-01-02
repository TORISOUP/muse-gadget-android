package jp.nuits.muse.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Streaming microphone PCM16LE conditioner: an optional first-order high-pass filter (default 80 Hz,
 * matching the official firmware's DC and low-frequency rumble filter), optional noise-floor-guarded
 * slow automatic preamp gain ([autoGain]) for quiet far-field microphones, manual software gain in dB
 * ([gainDb]), and a C1-continuous soft-knee limiter above [SOFT_KNEE_AMPLITUDE] when amplifying.
 *
 * When [autoGain] is enabled, stationary background noise is tracked over 20 ms windows (ignoring
 * digital silence from hardware mic mute and resisting upward drift during speech bursts) and boosted
 * at most up to [TARGET_NOISE_CEILING_RMS] (strictly below the 120 RMS speech-activity gate and 300 RMS
 * wake-call speech gate) and at most by [maxAutoGainDb]. Loud close-talk peaks above
 * [SOFT_KNEE_AMPLITUDE] duck the automatic gain immediately without hard clipping.
 *
 * Filtering runs on the unscaled input before applying gain, so changing [gainDb] live during capture
 * or wake-word tuning introduces no DC step click.
 */
class MicPcmConditioner(
    val sampleRateHz: Int,
    val highPassHz: Double = DEFAULT_HIGH_PASS_HZ,
    gainDb: Double = 0.0,
    val autoGain: Boolean = false,
    val maxAutoGainDb: Double = DEFAULT_MAX_AUTO_GAIN_DB,
) {
    companion object {
        const val DEFAULT_HIGH_PASS_HZ = 80.0
        const val MIN_HIGH_PASS_HZ = 10.0
        const val MAX_HIGH_PASS_HZ = 400.0
        const val MIN_GAIN_DB = -24.0
        const val MAX_GAIN_DB = 30.0
        const val DEFAULT_MAX_AUTO_GAIN_DB = 15.0
        const val MAX_AUTO_GAIN_LIMIT_DB = 24.0
        internal const val TARGET_NOISE_CEILING_RMS = 95.0
        private const val DIGITAL_SILENCE_RMS = 0.5
        private const val SPEECH_GATE_RATIO = 2.5
        private const val NOISE_DOWN_ALPHA = 0.18
        private const val NOISE_UP_AMBIENT_FACTOR = 1.006 // ~2.6 dB/s on steady ambient rise
        private const val NOISE_UP_SPEECH_FACTOR = 1.0006 // ~0.26 dB/s hold independent of speech amplitude
        private const val MAX_SPEECH_HOLD_WINDOWS = 75 // 1.5 s hold before treating sustained elevation as ambient
        private const val AUTO_RECOVERY_TAU_SEC = 0.12
        private const val SOFT_KNEE_AMPLITUDE = 26214.0 // ~80% full scale (-1.94 dBFS)
        private const val SOFT_HEADROOM = 32767.0 - SOFT_KNEE_AMPLITUDE
        private const val INV_SOFT_HEADROOM = 1.0 / SOFT_HEADROOM

        // C-infinity rational Padé [5/5] + range-reduction tanh for x >= 0 (max error < 1e-7 vs libm tanh,
        // i.e. < 0.0007 LSB on 16-bit PCM after scaling by SOFT_HEADROOM = 6553).
        private fun fastTanhPositive(x: Double): Double {
            if (x >= 9.0) return 1.0
            if (x <= 1.0) {
                val x2 = x * x
                return (x * (945.0 + x2 * (105.0 + x2))) / (945.0 + x2 * (420.0 + x2 * 15.0))
            }
            if (x <= 4.0) {
                val u = x * 0.25
                val u2 = u * u
                var t = (u * (945.0 + u2 * (105.0 + u2))) / (945.0 + u2 * (420.0 + u2 * 15.0))
                t = (2.0 * t) / (1.0 + t * t)
                return (2.0 * t) / (1.0 + t * t)
            }
            val u = x * 0.125
            val u2 = u * u
            var t = (u * (945.0 + u2 * (105.0 + u2))) / (945.0 + u2 * (420.0 + u2 * 15.0))
            t = (2.0 * t) / (1.0 + t * t)
            t = (2.0 * t) / (1.0 + t * t)
            return (2.0 * t) / (1.0 + t * t)
        }

        internal fun validateGainDb(db: Double) {
            require(db.isFinite() && db in MIN_GAIN_DB..MAX_GAIN_DB) {
                "Mic gain must be between $MIN_GAIN_DB and $MAX_GAIN_DB dB"
            }
        }

        internal fun validateHighPassHz(highPassHz: Double, sampleRateHz: Int = 16000) {
            require(sampleRateHz > 0) { "Sample rate must be positive" }
            require(
                highPassHz.isFinite() && (
                    highPassHz == 0.0 ||
                        (highPassHz in MIN_HIGH_PASS_HZ..MAX_HIGH_PASS_HZ && highPassHz < sampleRateHz / 2.0)
                    )
            ) {
                "High-pass cutoff must be 0.0 (disabled) or in $MIN_HIGH_PASS_HZ..$MAX_HIGH_PASS_HZ Hz below Nyquist"
            }
        }

        private fun dbToScale(db: Double): Double {
            validateGainDb(db)
            return if (db == 0.0) 1.0 else 10.0.pow(db / 20.0)
        }
    }

    init {
        validateHighPassHz(highPassHz, sampleRateHz)
        require(maxAutoGainDb.isFinite() && maxAutoGainDb in 0.0..MAX_AUTO_GAIN_LIMIT_DB) {
            "Max auto gain must be between 0.0 and $MAX_AUTO_GAIN_LIMIT_DB dB"
        }
    }

    private val hpfAlpha: Double = if (highPassHz == 0.0) {
        0.0
    } else {
        1.0 / (1.0 + 2.0 * PI * highPassHz / sampleRateHz.toDouble())
    }

    private val maxAutoScale: Double = if (!autoGain || maxAutoGainDb == 0.0) {
        1.0
    } else {
        10.0.pow(maxAutoGainDb / 20.0)
    }
    private val useAutoGain: Boolean = autoGain && maxAutoScale > 1.0
    private val windowSamples: Int = maxOf(1, sampleRateHz / 50) // 20 ms analysis window
    private val autoSmoothPerSample: Double = (1.0 / (AUTO_RECOVERY_TAU_SEC * sampleRateHz)).coerceIn(1e-5, 0.25)

    @Volatile
    private var currentGainDb: Double = 0.0

    @Volatile
    private var gainScale: Double = 1.0

    @Volatile
    private var publishedAutoScale: Double = 1.0

    @Volatile
    private var publishedLastFrameAutoScale: Double = 1.0

    /** Manual software gain in dB ([MIN_GAIN_DB]..[MAX_GAIN_DB]). Can be updated while streaming. */
    var gainDb: Double
        get() = currentGainDb
        set(value) {
            val scale = dbToScale(value)
            currentGainDb = value
            gainScale = scale
        }

    /** Live automatic preamp scale (`1.0` when [autoGain] is disabled or inactive). */
    val autoGainScale: Double
        get() = if (useAutoGain) publishedAutoScale else 1.0

    /**
     * Effective RMS automatic preamp scale actually applied across the most recent [process] call
     * (`1.0` when [autoGain] is disabled or before any frame is processed). Tracks within-frame
     * gain changes such as peak ducking so downstream speech-activity checks stay gain-invariant.
     */
    val lastFrameAutoGainScale: Double
        get() = if (useAutoGain) publishedLastFrameAutoScale else 1.0

    /** Total currently applied gain in dB (manual [gainDb] plus live [autoGain] boost). */
    val appliedGainDb: Double
        get() = currentGainDb + if (useAutoGain) 20.0 * log10(publishedAutoScale) else 0.0

    private var initialized = false
    private var x1 = 0.0
    private var y1 = 0.0

    private var noiseInitialized = false
    private var noiseFloorRms = 0.0
    private var targetAutoScale = 1.0
    private var liveAutoScale = 1.0
    private var winCount = 0
    private var winSumSq = 0.0
    private var winTransitions = 0
    private var speechHoldWindows = 0
    private var lastRawSample = 0.0

    init {
        this.gainDb = gainDb
    }

    /** Clears high-pass filter and auto-gain history while preserving manual [gainDb]. */
    @Synchronized
    fun reset() {
        initialized = false
        x1 = 0.0
        y1 = 0.0
        noiseInitialized = false
        noiseFloorRms = 0.0
        targetAutoScale = 1.0
        liveAutoScale = 1.0
        publishedAutoScale = 1.0
        publishedLastFrameAutoScale = 1.0
        winCount = 0
        winSumSq = 0.0
        winTransitions = 0
        speechHoldWindows = 0
        lastRawSample = 0.0
    }

    /** Returns a conditioned copy of [pcmLe] (signed 16-bit little-endian mono PCM). */
    fun process(pcmLe: ByteArray): ByteArray {
        require(pcmLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val copy = pcmLe.copyOf()
        processInPlace(copy, copy.size)
        return copy
    }

    @Synchronized
    internal fun processInPlace(pcmLe: ByteArray, length: Int = pcmLe.size) {
        require(length in 0..pcmLe.size && length % 2 == 0) { "Expected whole PCM16LE samples" }
        if (length == 0) return
        val scale = gainScale
        if (hpfAlpha == 0.0 && scale == 1.0 && !useAutoGain) return

        val useHpf = hpfAlpha > 0.0
        val alpha = hpfAlpha
        var prevX = x1
        var prevY = y1
        var init = initialized

        if (!useAutoGain) {
            val needSoftLimit = scale > 1.0
            var idx = 0
            while (idx < length) {
                val lo = pcmLe[idx].toInt() and 0xff
                val hi = pcmLe[idx + 1].toInt() shl 8
                val sample = (lo or hi).toShort().toDouble()

                val filtered = if (!useHpf) {
                    sample
                } else if (!init) {
                    init = true
                    prevX = sample
                    prevY = 0.0
                    0.0
                } else {
                    val y = alpha * (prevY + sample - prevX)
                    prevX = sample
                    prevY = y
                    y
                }

                val scaled = filtered * scale
                val outSample = if (needSoftLimit && abs(scaled) > SOFT_KNEE_AMPLITUDE) {
                    val excess = abs(scaled) - SOFT_KNEE_AMPLITUDE
                    val limited = SOFT_KNEE_AMPLITUDE + SOFT_HEADROOM * fastTanhPositive(excess * INV_SOFT_HEADROOM)
                    val signed = if (scaled < 0.0) -limited else limited
                    round(signed).toInt().coerceIn(-32768, 32767)
                } else {
                    round(scaled).toInt().coerceIn(-32768, 32767)
                }

                pcmLe[idx] = (outSample and 0xff).toByte()
                pcmLe[idx + 1] = ((outSample ushr 8) and 0xff).toByte()
                idx += 2
            }
            if (useHpf) {
                initialized = init
                x1 = prevX
                y1 = prevY
            }
            return
        }

        var autoScale = liveAutoScale
        var desiredAuto = targetAutoScale
        var wCount = winCount
        var wSumSq = winSumSq
        var wTrans = winTransitions
        var sHold = speechHoldWindows
        var prevRaw = lastRawSample
        val minActiveTransitions = maxOf(1, windowSamples / 16)
        var frameManualSumSq = 0.0
        var frameOutSumSq = 0.0

        var idx = 0
        while (idx < length) {
            val lo = pcmLe[idx].toInt() and 0xff
            val hi = pcmLe[idx + 1].toInt() shl 8
            val sample = (lo or hi).toShort().toDouble()

            val filtered = if (!useHpf) {
                sample
            } else if (!init) {
                init = true
                prevX = sample
                prevY = 0.0
                0.0
            } else {
                val y = alpha * (prevY + sample - prevX)
                prevX = sample
                prevY = y
                y
            }

            if (sample != prevRaw) {
                wTrans++
                prevRaw = sample
            }
            autoScale += autoSmoothPerSample * (desiredAuto - autoScale)
            val manual = filtered * scale
            val absManual = abs(manual)
            if (absManual * autoScale > SOFT_KNEE_AMPLITUDE) {
                autoScale = maxOf(1.0, SOFT_KNEE_AMPLITUDE / absManual)
            }
            wSumSq += filtered * filtered
            if (++wCount >= windowSamples) {
                val rms = sqrt(wSumSq / wCount)
                val active = wTrans >= minActiveTransitions
                wCount = 0
                wSumSq = 0.0
                wTrans = 0
                if (active && rms >= DIGITAL_SILENCE_RMS) {
                    if (!noiseInitialized) {
                        noiseInitialized = true
                        noiseFloorRms = minOf(rms, TARGET_NOISE_CEILING_RMS)
                        sHold = 0
                    } else if (rms < noiseFloorRms) {
                        noiseFloorRms += NOISE_DOWN_ALPHA * (rms - noiseFloorRms)
                        sHold = 0
                    } else {
                        val upFactor = if (rms <= noiseFloorRms * SPEECH_GATE_RATIO) {
                            sHold = 0
                            NOISE_UP_AMBIENT_FACTOR
                        } else if (++sHold <= MAX_SPEECH_HOLD_WINDOWS) {
                            NOISE_UP_SPEECH_FACTOR
                        } else {
                            NOISE_UP_AMBIENT_FACTOR
                        }
                        noiseFloorRms = minOf(rms, noiseFloorRms * upFactor)
                    }
                    val effectiveNoise = maxOf(noiseFloorRms * scale, 1e-6)
                    desiredAuto = (TARGET_NOISE_CEILING_RMS / effectiveNoise).coerceIn(1.0, maxAutoScale)
                }
            }

            val effectiveScale = scale * autoScale
            val scaled = manual * autoScale
            val outSample = if (effectiveScale > 1.0 && abs(scaled) > SOFT_KNEE_AMPLITUDE) {
                val excess = abs(scaled) - SOFT_KNEE_AMPLITUDE
                val limited = SOFT_KNEE_AMPLITUDE + SOFT_HEADROOM * fastTanhPositive(excess * INV_SOFT_HEADROOM)
                val signed = if (scaled < 0.0) -limited else limited
                round(signed).toInt().coerceIn(-32768, 32767)
            } else {
                round(scaled).toInt().coerceIn(-32768, 32767)
            }
            frameManualSumSq += manual * manual
            val outDouble = outSample.toDouble()
            frameOutSumSq += outDouble * outDouble

            pcmLe[idx] = (outSample and 0xff).toByte()
            pcmLe[idx + 1] = ((outSample ushr 8) and 0xff).toByte()
            idx += 2
        }

        if (useHpf) {
            initialized = init
            x1 = prevX
            y1 = prevY
        }
        liveAutoScale = autoScale
        targetAutoScale = desiredAuto
        publishedAutoScale = autoScale
        publishedLastFrameAutoScale = if (frameManualSumSq > 0.0) {
            maxOf(1.0, sqrt(frameOutSumSq / frameManualSumSq))
        } else {
            autoScale
        }
        winCount = wCount
        winSumSq = wSumSq
        winTransitions = wTrans
        speechHoldWindows = sHold
        lastRawSample = prevRaw
    }
}
