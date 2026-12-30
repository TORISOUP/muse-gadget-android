package jp.nuits.muse.protocol

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Only controls call timeouts. Never discard quiet PCM based on this estimate.
 *
 * Audio is judged in 40 ms windows every 20 ms at its level before automatic gain, so the result
 * does not depend on the frame size a source happens to use. Speech is 80 ms of voiced sound whose
 * pitch or timbre keeps moving. Room noise is not periodic at any level, and a steady tone, buzzer,
 * chord or spaced beep sequence repeats the same shape instead of moving.
 *
 * [loudNoiseCounts] also accepts an unvoiced burst at or above 120 RMS that rises out of the room and
 * falls back within 400 ms: speech buried in a loud room looks like that, and so does a knock. Leave
 * it off where one false hit cannot be taken back.
 */
internal class SpeechActivity(private val loudNoiseCounts: Boolean = true) {
    private class Window(
        val level: Double,
        /** Repeats at a voice-range pitch, as both voices and tones do. */
        val voiced: Boolean,
        /** Voiced and sounding like the windows just before it. */
        val steady: Boolean,
        /** Pre-emphasized autocorrelation at 8 kHz, which follows pitch and timbre but not level. */
        val shape: DoubleArray?,
    )

    /** Immutable, so a caller can look at a frame and commit it only once it was really sent. */
    internal class State private constructor(
        private val tail: DoubleArray,
        private val windows: List<Window>,
        private val hops: Int,
        val speech: Boolean,
        /** The official 300 RMS rule on consecutive 40 ms of audio, whatever the frame size. */
        val loud: Boolean,
    ) {
        constructor() : this(DoubleArray(0), emptyList(), 0, false, false)

        fun next(unboosted24k: DoubleArray, loudNoiseCounts: Boolean): State {
            val samples = tail + unboosted24k
            if (samples.size < WINDOW) return State(samples, windows, hops, speech, loud)
            var kept = windows
            var speech = false
            var loud = false
            var start = 0
            while (samples.size - start >= WINDOW) {
                kept = kept.takeLast(HISTORY - 1) + window(samples, start, kept)
                speech = speech || hasVoice(kept) || loudNoiseCounts && hasBurst(kept)
                if ((hops + start / HOP) % 2 == 0) loud = loud || kept.last().level >= LOUD_RMS
                start += HOP
            }
            return State(samples.copyOfRange(start, samples.size), kept, (hops + start / HOP) % 2, speech, loud)
        }
    }

    private var state = State()

    fun preview(unboosted24k: DoubleArray): State = state.next(unboosted24k, loudNoiseCounts)

    fun commit(next: State) {
        state = next
    }

    fun update(unboosted24k: DoubleArray): Boolean {
        state = preview(unboosted24k)
        return state.speech
    }

    fun reset() {
        state = State()
    }

    companion object {
        private const val WINDOW = 960 // 40 ms at 24 kHz
        private const val HOP = 480
        private const val HISTORY = 21 // Windows spanning 400 ms from first to last
        private const val LOUD_RMS = 300.0
        private const val BURST_RMS = 120.0
        private const val BURST_RATIO = 1.8
        private const val MIN_VOICE_RMS = 45.0
        private const val MIN_VOICING = 0.46
        private const val STEADY_SIMILARITY = 0.97
        private const val VOICE_SPAN = 10
        private const val VOICE_WINDOWS = 3 // 80 ms
        private const val PRE_EMPHASIS = 0.95
        private const val MIN_PITCH_LAG_8K = 6
        private const val MAX_PITCH_LAG_8K = 80

        internal fun normalizeScale(autoGainScale: Double): Double =
            if (autoGainScale.isFinite() && autoGainScale > 1.0) autoGainScale else 1.0

        /** 24 kHz samples at the level the microphone delivered, before automatic gain. */
        internal fun unboosted24k(
            pcm: ByteArray,
            autoGainScale: Double = 1.0,
            sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
        ): DoubleArray {
            val step = sampleRateHz / RealtimeVoiceCall.SAMPLE_RATE
            val divisor = step * normalizeScale(autoGainScale)
            return DoubleArray(pcm.size / 2 / step) { i ->
                var sum = 0
                for (k in 0 until step) {
                    val b = (i * step + k) * 2
                    sum += ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort()
                }
                sum / divisor
            }
        }

        private fun hasVoice(windows: List<Window>): Boolean {
            val recent = windows.takeLast(VOICE_SPAN)
            val voiced = recent.count { it.voiced }
            return voiced >= VOICE_WINDOWS && recent.count { it.steady } * 4 <= voiced
        }

        private fun hasBurst(windows: List<Window>): Boolean {
            if (windows.any { it.voiced }) return false
            val now = windows.last().level
            var before = Double.MAX_VALUE
            for (i in 0..windows.size - 4) {
                before = min(before, windows[i].level)
                val burst = min(windows[i].level, min(windows[i + 1].level, windows[i + 2].level))
                if (burst >= BURST_RMS && burst >= BURST_RATIO * max(before, now)) return true
            }
            return false
        }

        private fun window(samples: DoubleArray, start: Int, previous: List<Window>): Window {
            var energy = 0.0
            for (i in start until start + WINDOW) energy += samples[i] * samples[i]
            val level = sqrt(energy / WINDOW)
            if (level < MIN_VOICE_RMS) return Window(level, voiced = false, steady = false, shape = null)

            val s8 = DoubleArray(WINDOW / 3) { i ->
                (samples[start + 3 * i] + samples[start + 3 * i + 1] + samples[start + 3 * i + 2]) / 3
            }
            val m = s8.size - 1
            val pre = DoubleArray(m) { i -> s8[i + 1] - PRE_EMPHASIS * s8[i] }
            val sums = DoubleArray(m + 1)
            for (i in 0 until m) sums[i + 1] = sums[i] + pre[i] * pre[i]
            val shape = DoubleArray(MAX_PITCH_LAG_8K)
            var voicing = 0.0
            for (lag in 1..MAX_PITCH_LAG_8K) {
                var product = 0.0
                for (i in 0 until m - lag) product += pre[i] * pre[i + lag]
                val head = sums[m - lag]
                val tail = sums[m] - sums[lag]
                val mean = sqrt(head * tail)
                if (lag >= MIN_PITCH_LAG_8K && mean > 1e-6) voicing = max(voicing, product / mean)
                // Dividing by the weaker side keeps a tone that starts mid-window looking like itself.
                val weaker = min(head, tail)
                if (weaker > 1e-6) shape[lag - 1] = (product / weaker).coerceIn(-1.0, 1.0)
            }
            if (voicing < MIN_VOICING) return Window(level, voiced = false, steady = false, shape = null)
            val norm = sqrt(dot(shape, shape))
            for (i in shape.indices) shape[i] /= norm
            val steady = previous.takeLast(2).any {
                it.voiced && dot(it.shape!!, shape) >= STEADY_SIMILARITY
            }
            return Window(level, voiced = true, steady = steady, shape = shape)
        }

        private fun dot(a: DoubleArray, b: DoubleArray): Double {
            var sum = 0.0
            for (i in a.indices) sum += a[i] * b[i]
            return sum
        }
    }
}
