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
        val p0Taps = PHASE0_TAPS
        val p1Taps = PHASE1_TAPS
        val p2Taps = PHASE2_TAPS
        var inPos = 0
        var outPos = 0
        var idx = inTotal
        var remaining = count
        // Cold-start scalar path until history is primed and idx is even.
        while (remaining > 0 && (idx < 96L || (idx and 1L) != 0L)) {
            val lo = pcm16kLe[inPos].toInt() and 0xFF
            val hi = pcm16kLe[inPos + 1].toInt() shl 8
            inPos += 2
            val sample = (lo or hi).toShort().toDouble()
            val slot = (idx and HISTORY_MASK.toLong()).toInt()
            hist[slot] = sample
            hist[slot + HISTORY] = sample
            if ((idx and 1L) == 0L) {
                val s0 = dot(p0Taps, idx - 96L).toInt()
                bytes[outPos] = (s0 and 0xFF).toByte()
                bytes[outPos + 1] = ((s0 ushr 8) and 0xFF).toByte()
                val s1 = dot(p1Taps, idx - 95L).toInt()
                bytes[outPos + 2] = (s1 and 0xFF).toByte()
                bytes[outPos + 3] = ((s1 ushr 8) and 0xFF).toByte()
                outPos += 4
            } else {
                val s2 = dot(p2Taps, idx - 95L).toInt()
                bytes[outPos] = (s2 and 0xFF).toByte()
                bytes[outPos + 1] = ((s2 ushr 8) and 0xFF).toByte()
                outPos += 2
            }
            idx++
            remaining--
        }
        // Steady-state fused 2-in -> 3-out pass: computes phases 0, 1, 2 in one sweep over the
        // mirrored history ring (3 independent FMA chains, 3x fewer history loads, bit-exact order).
        while (remaining >= 2) {
            val sample0 = ((pcm16kLe[inPos].toInt() and 0xFF) or (pcm16kLe[inPos + 1].toInt() shl 8)).toShort().toDouble()
            val sample1 = ((pcm16kLe[inPos + 2].toInt() and 0xFF) or (pcm16kLe[inPos + 3].toInt() shl 8)).toShort().toDouble()
            inPos += 4
            val slot0 = (idx and HISTORY_MASK.toLong()).toInt()
            val slot1 = (slot0 + 1) and HISTORY_MASK
            hist[slot0] = sample0
            hist[slot0 + HISTORY] = sample0
            hist[slot1] = sample1
            hist[slot1 + HISTORY] = sample1

            // Base index for idx - 95 (PHASE0[1..95] and PHASE1[0..95] start here; PHASE2[0..95] starts at h + 1).
            val h = (slot0 - 95) and HISTORY_MASK
            var acc0 = 0.0 // PHASE0_TAPS[0] and PHASE0_TAPS[96] are exact 0.0 (Hann endpoints).
            var acc1 = 0.0
            var acc2 = 0.0
            var prev = hist[h]
            var k = 0
            while (k < 95) {
                val next = hist[h + k + 1]
                acc0 += p0Taps[k + 1] * prev
                acc1 += p1Taps[k] * prev
                acc2 += p2Taps[k] * next
                prev = next
                k++
            }
            acc1 += p1Taps[95] * prev
            acc2 += p2Taps[95] * hist[h + 96]

            val s0 = round(acc0).toInt().coerceIn(-32768, 32767)
            val s1 = round(acc1).toInt().coerceIn(-32768, 32767)
            val s2 = round(acc2).toInt().coerceIn(-32768, 32767)
            bytes[outPos] = (s0 and 0xFF).toByte()
            bytes[outPos + 1] = ((s0 ushr 8) and 0xFF).toByte()
            bytes[outPos + 2] = (s1 and 0xFF).toByte()
            bytes[outPos + 3] = ((s1 ushr 8) and 0xFF).toByte()
            bytes[outPos + 4] = (s2 and 0xFF).toByte()
            bytes[outPos + 5] = ((s2 ushr 8) and 0xFF).toByte()
            outPos += 6
            idx += 2
            remaining -= 2
        }
        if (remaining == 1) {
            val lo = pcm16kLe[inPos].toInt() and 0xFF
            val hi = pcm16kLe[inPos + 1].toInt() shl 8
            val sample = (lo or hi).toShort().toDouble()
            val slot = (idx and HISTORY_MASK.toLong()).toInt()
            hist[slot] = sample
            hist[slot + HISTORY] = sample
            val s0 = dot(p0Taps, idx - 96L).toInt()
            bytes[outPos] = (s0 and 0xFF).toByte()
            bytes[outPos + 1] = ((s0 ushr 8) and 0xFF).toByte()
            val s1 = dot(p1Taps, idx - 95L).toInt()
            bytes[outPos + 2] = (s1 and 0xFF).toByte()
            bytes[outPos + 3] = ((s1 ushr 8) and 0xFF).toByte()
            idx++
        }
        inTotal = idx
        return bytes
    }
}
