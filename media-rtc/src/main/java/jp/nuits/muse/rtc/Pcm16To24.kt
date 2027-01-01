package jp.nuits.muse.rtc

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/**
 * Streaming 16 kHz to 24 kHz PCM16LE resampler (up by 3, windowed-sinc low pass at 7.72 kHz, down by
 * 2). For a microphone that only runs at 16 kHz: Android's capture path resamples by linear
 * interpolation, which costs a wake word detector part of its score. Preserves speech and sibilants
 * up to the 7.5 kHz wake-word filterbank limit while suppressing 16 kHz imaging above 8 kHz. The
 * output lags the input by 3.0 ms and is exactly 1.5 times as long, for any input of whole sample pairs.
 */
class Pcm16To24 {
    companion object {
        private const val HALF = 144
        private const val HISTORY = 128
        private const val HISTORY_MASK = HISTORY - 1

        /** The 48 kHz prototype filter, scaled for the gain of 3 the zero stuffing takes away. */
        internal val TAPS: DoubleArray = run {
            val count = 2 * HALF + 1
            val fc = 7_720.0 / 48_000.0
            val raw = DoubleArray(count) { i ->
                val m = (i - HALF).toDouble()
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.5 - 0.5 * cos(2 * PI * i / (count - 1))
                sinc * w
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[i] * 3.0 / sum }
        }

        // Polyphase decomposition of TAPS for output phases outTotal % 3 == 0, 1, 2.
        // Produces bit-identical results to the prototype sum without 64-bit modulo/division in the inner loop.
        private val PHASE0_TAPS = DoubleArray(97) { m -> TAPS[m * 3] }
        private val PHASE1_TAPS = DoubleArray(96) { m -> TAPS[m * 3 + 1] }
        private val PHASE2_TAPS = DoubleArray(96) { m -> TAPS[m * 3 + 2] }
    }

    // Mirrored ring buffer (2 * HISTORY) lets inner dot products read contiguously without wrap checks.
    private val history = DoubleArray(HISTORY * 2)
    private var inTotal = 0L

    fun reset() {
        history.fill(0.0)
        inTotal = 0L
    }

    private fun dot(taps: DoubleArray, firstSampleIdx: Long): Short {
        val len = taps.size
        var m = if (firstSampleIdx < 0L) (-firstSampleIdx).toInt() else 0
        var h = ((firstSampleIdx + m) and HISTORY_MASK.toLong()).toInt()
        val hist = history
        var acc = 0.0
        while (m < len) {
            acc += taps[m] * hist[h]
            m++
            h++
        }
        return round(acc).toInt().coerceIn(-32768, 32767).toShort()
    }

    fun feed(pcm16kLe: ByteArray): ByteArray {
        require(pcm16kLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val count = pcm16kLe.size / 2
        if (count == 0) return ByteArray(0)
        // Each even input sample (2k) produces 2 outputs (phases 0 & 1); each odd input (2k+1) produces 1 (phase 2).
        val evenCount = if ((inTotal and 1L) == 0L) (count + 1) ushr 1 else count ushr 1
        val produced = count + evenCount
        val bytes = ByteArray(produced * 2)
        val hist = history
        var inPos = 0
        var outPos = 0
        var idx = inTotal
        repeat(count) {
            val lo = pcm16kLe[inPos].toInt() and 0xFF
            val hi = pcm16kLe[inPos + 1].toInt() shl 8
            inPos += 2
            val sample = (lo or hi).toShort().toDouble()
            val slot = (idx and HISTORY_MASK.toLong()).toInt()
            hist[slot] = sample
            hist[slot + HISTORY] = sample
            if ((idx and 1L) == 0L) {
                val s0 = dot(PHASE0_TAPS, idx - 96L).toInt()
                bytes[outPos] = (s0 and 0xFF).toByte()
                bytes[outPos + 1] = ((s0 ushr 8) and 0xFF).toByte()
                val s1 = dot(PHASE1_TAPS, idx - 95L).toInt()
                bytes[outPos + 2] = (s1 and 0xFF).toByte()
                bytes[outPos + 3] = ((s1 ushr 8) and 0xFF).toByte()
                outPos += 4
            } else {
                val s2 = dot(PHASE2_TAPS, idx - 95L).toInt()
                bytes[outPos] = (s2 and 0xFF).toByte()
                bytes[outPos + 1] = ((s2 ushr 8) and 0xFF).toByte()
                outPos += 2
            }
            idx++
        }
        inTotal = idx
        return bytes
    }
}
