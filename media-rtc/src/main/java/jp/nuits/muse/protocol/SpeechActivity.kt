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

    internal class Scratch {
        var samples = DoubleArray(WINDOW + HOP)
        val s8 = DoubleArray(WINDOW / 3)
        val pre = DoubleArray(WINDOW / 3 - 1)
        val sums = DoubleArray(WINDOW / 3)
        val products = DoubleArray(MAX_PITCH_LAG_8K)
        val shape = DoubleArray(MAX_PITCH_LAG_8K)

        fun ensureSamples(size: Int): DoubleArray {
            if (samples.size < size) samples = DoubleArray(size)
            return samples
        }
    }

    /** Immutable, so a caller can look at a frame and commit it only once it was really sent. */
    internal class State private constructor(
        private val tail: DoubleArray,
        private val windows: Array<Window>,
        private val hops: Int,
        val speech: Boolean,
        /** The official 300 RMS rule on consecutive 40 ms of audio, whatever the frame size. */
        val loud: Boolean,
    ) {
        constructor() : this(EMPTY_DOUBLES, EMPTY_WINDOWS, 0, false, false)

        fun next(unboosted24k: DoubleArray, loudNoiseCounts: Boolean): State =
            next(unboosted24k, loudNoiseCounts, Scratch())

        internal fun next(unboosted24k: DoubleArray, loudNoiseCounts: Boolean, scratch: Scratch): State {
            val tailLen = tail.size
            val total = tailLen + unboosted24k.size
            if (total < WINDOW) {
                val joined = DoubleArray(total)
                if (tailLen > 0) System.arraycopy(tail, 0, joined, 0, tailLen)
                System.arraycopy(unboosted24k, 0, joined, tailLen, unboosted24k.size)
                return State(joined, windows, hops, speech, loud)
            }
            val samples = if (tailLen == 0) {
                unboosted24k
            } else {
                val buf = scratch.ensureSamples(total)
                System.arraycopy(tail, 0, buf, 0, tailLen)
                System.arraycopy(unboosted24k, 0, buf, tailLen, unboosted24k.size)
                buf
            }
            var kept = windows
            var speech = false
            var loud = false
            var start = 0
            while (total - start >= WINDOW) {
                val w = window(samples, start, kept, scratch)
                val keepCount = min(kept.size, HISTORY - 1)
                val keepFrom = kept.size - keepCount
                kept = Array(keepCount + 1) { idx -> if (idx < keepCount) kept[keepFrom + idx] else w }
                speech = speech || hasVoice(kept) || loudNoiseCounts && hasBurst(kept)
                if ((hops + start / HOP) % 2 == 0) loud = loud || w.level >= LOUD_RMS
                start += HOP
            }
            val remLen = total - start
            val nextTail = if (remLen == 0) EMPTY_DOUBLES else samples.copyOfRange(start, total)
            return State(nextTail, kept, (hops + start / HOP) % 2, speech, loud)
        }
    }

    private var state = State()
    private val scratch = Scratch()

    fun preview(unboosted24k: DoubleArray): State = state.next(unboosted24k, loudNoiseCounts, scratch)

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
        private val EMPTY_DOUBLES = DoubleArray(0)
        private val EMPTY_WINDOWS = emptyArray<Window>()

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
            val n = pcm.size / 2 / step
            val out = DoubleArray(n)
            if (step == 1) {
                if (divisor == 1.0) {
                    var b = 0
                    for (i in 0 until n) {
                        out[i] = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                        b += 2
                    }
                } else {
                    var b = 0
                    for (i in 0 until n) {
                        out[i] = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble() / divisor
                        b += 2
                    }
                }
            } else if (step == 2) {
                var b = 0
                for (i in 0 until n) {
                    val s0 = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toInt()
                    val s1 = ((pcm[b + 2].toInt() and 0xff) or (pcm[b + 3].toInt() shl 8)).toShort().toInt()
                    out[i] = (s0 + s1) / divisor
                    b += 4
                }
            } else {
                for (i in 0 until n) {
                    var sum = 0
                    for (k in 0 until step) {
                        val b = (i * step + k) * 2
                        sum += ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort()
                    }
                    out[i] = sum / divisor
                }
            }
            return out
        }

        /** Single-pass PCM16LE RMS and unboosted 24 kHz extraction for [MicInput.prepare]. */
        internal fun rmsAndUnboosted24k(
            pcm: ByteArray,
            normalizedScale: Double,
            sampleRateHz: Int,
        ): Pair<Int, DoubleArray> {
            val totalSamples = pcm.size / 2
            if (totalSamples == 0) return 0 to EMPTY_DOUBLES
            val step = sampleRateHz / RealtimeVoiceCall.SAMPLE_RATE
            val divisor = step * normalizedScale
            val n = totalSamples / step
            val out = DoubleArray(n)
            var sumSq = 0.0
            if (step == 1) {
                var b = 0
                if (divisor == 1.0) {
                    for (i in 0 until n) {
                        val v = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                        sumSq += v * v
                        out[i] = v
                        b += 2
                    }
                } else {
                    for (i in 0 until n) {
                        val v = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                        sumSq += v * v
                        out[i] = v / divisor
                        b += 2
                    }
                }
            } else if (step == 2) {
                var b = 0
                for (i in 0 until n) {
                    val v0 = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toInt()
                    val v1 = ((pcm[b + 2].toInt() and 0xff) or (pcm[b + 3].toInt() shl 8)).toShort().toInt()
                    sumSq += v0.toDouble() * v0 + v1.toDouble() * v1
                    out[i] = (v0 + v1) / divisor
                    b += 4
                }
                while (b + 1 < pcm.size) {
                    val v = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                    sumSq += v * v
                    b += 2
                }
            } else {
                var b = 0
                for (i in 0 until n) {
                    var sum = 0
                    for (k in 0 until step) {
                        val v = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toInt()
                        sumSq += v.toDouble() * v
                        sum += v
                        b += 2
                    }
                    out[i] = sum / divisor
                }
                while (b + 1 < pcm.size) {
                    val v = ((pcm[b].toInt() and 0xff) or (pcm[b + 1].toInt() shl 8)).toShort().toDouble()
                    sumSq += v * v
                    b += 2
                }
            }
            return sqrt(sumSq / totalSamples).toInt() to out
        }

        private fun hasVoice(windows: Array<Window>): Boolean {
            val from = max(0, windows.size - VOICE_SPAN)
            var voiced = 0
            var steady = 0
            for (i in from until windows.size) {
                val w = windows[i]
                if (w.voiced) voiced++
                if (w.steady) steady++
            }
            return voiced >= VOICE_WINDOWS && steady * 4 <= voiced
        }

        private fun hasBurst(windows: Array<Window>): Boolean {
            val size = windows.size
            for (i in 0 until size) if (windows[i].voiced) return false
            val now = windows[size - 1].level
            var before = Double.MAX_VALUE
            val limit = size - 4
            for (i in 0..limit) {
                val l0 = windows[i].level
                before = min(before, l0)
                val burst = min(l0, min(windows[i + 1].level, windows[i + 2].level))
                if (burst >= BURST_RMS && burst >= BURST_RATIO * max(before, now)) return true
            }
            return false
        }

        private fun window(samples: DoubleArray, start: Int, previous: Array<Window>, scratch: Scratch): Window {
            var energy = 0.0
            val end = start + WINDOW
            for (i in start until end) {
                val v = samples[i]
                energy += v * v
            }
            val level = sqrt(energy / WINDOW)
            if (level < MIN_VOICE_RMS) return Window(level, voiced = false, steady = false, shape = null)

            val s8 = scratch.s8
            val pre = scratch.pre
            val sums = scratch.sums
            val products = scratch.products
            val shape = scratch.shape
            val n8 = s8.size
            var si = start
            for (i in 0 until n8) {
                s8[i] = (samples[si] + samples[si + 1] + samples[si + 2]) / 3.0
                si += 3
            }
            val m = n8 - 1
            var runSum = 0.0
            sums[0] = 0.0
            for (i in 0 until m) {
                val p = s8[i + 1] - PRE_EMPHASIS * s8[i]
                pre[i] = p
                runSum += p * p
                sums[i + 1] = runSum
            }
            val totalSum = sums[m]
            var voicing = 0.0
            var voicingSq = 0.0
            // 8-lag simultaneous inner loop reuses pre[i] 8x and hides FP64 latency while keeping
            // identical left-to-right summation order for every lag. Defers sqrt to positive candidates
            // that can beat current best voicing, and defers shape computation until voiced.
            var lag = 1
            while (lag <= MAX_PITCH_LAG_8K) {
                val l0 = lag
                val l1 = lag + 1
                val l2 = lag + 2
                val l3 = lag + 3
                val l4 = lag + 4
                val l5 = lag + 5
                val l6 = lag + 6
                val l7 = lag + 7
                val lim7 = m - l7
                var p0 = 0.0
                var p1 = 0.0
                var p2 = 0.0
                var p3 = 0.0
                var p4 = 0.0
                var p5 = 0.0
                var p6 = 0.0
                var p7 = 0.0
                var i = 0
                while (i < lim7) {
                    val x = pre[i]
                    p0 += x * pre[i + l0]
                    p1 += x * pre[i + l1]
                    p2 += x * pre[i + l2]
                    p3 += x * pre[i + l3]
                    p4 += x * pre[i + l4]
                    p5 += x * pre[i + l5]
                    p6 += x * pre[i + l6]
                    p7 += x * pre[i + l7]
                    i++
                }
                for (r in 0 until 7) {
                    val idx = lim7 + r
                    val x = pre[idx]
                    p0 += x * pre[idx + l0]
                    if (r < 6) p1 += x * pre[idx + l1]
                    if (r < 5) p2 += x * pre[idx + l2]
                    if (r < 4) p3 += x * pre[idx + l3]
                    if (r < 3) p4 += x * pre[idx + l4]
                    if (r < 2) p5 += x * pre[idx + l5]
                    if (r < 1) p6 += x * pre[idx + l6]
                }

                products[l0 - 1] = p0
                products[l1 - 1] = p1
                products[l2 - 1] = p2
                products[l3 - 1] = p3
                products[l4 - 1] = p4
                products[l5 - 1] = p5
                products[l6 - 1] = p6
                products[l7 - 1] = p7

                val startCheck = max(lag, MIN_PITCH_LAG_8K)
                for (l in startCheck..l7) {
                    val prod = products[l - 1]
                    if (prod > 0.0) {
                        val ht = sums[m - l] * (totalSum - sums[l])
                        if (ht > 1e-12 && prod * prod > voicingSq * ht) {
                            val v = prod / sqrt(ht)
                            if (v > voicing) {
                                voicing = v
                                voicingSq = v * v
                            }
                        }
                    }
                }
                lag += 8
            }
            if (voicing < MIN_VOICING) return Window(level, voiced = false, steady = false, shape = null)
            var shapeNormSq = 0.0
            for (l in 1..MAX_PITCH_LAG_8K) {
                val weaker = min(sums[m - l], totalSum - sums[l])
                val v = if (weaker > 1e-6) (products[l - 1] / weaker).coerceIn(-1.0, 1.0) else 0.0
                shape[l - 1] = v
                shapeNormSq += v * v
            }
            val norm = sqrt(shapeNormSq)
            val savedShape = DoubleArray(MAX_PITCH_LAG_8K) { i -> shape[i] / norm }
            var steady = false
            val checkFrom = max(0, previous.size - 2)
            for (i in checkFrom until previous.size) {
                val prev = previous[i]
                if (prev.voiced && dot(prev.shape!!, savedShape) >= STEADY_SIMILARITY) {
                    steady = true
                    break
                }
            }
            return Window(level, voiced = true, steady = steady, shape = savedShape)
        }

        private fun dot(a: DoubleArray, b: DoubleArray): Double {
            var sum = 0.0
            for (i in a.indices) sum += a[i] * b[i]
            return sum
        }
    }
}
