package jp.nuits.muse.rtc

import java.io.Closeable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

object MuseOpusNative {
    init {
        System.loadLibrary("muse_opus")
    }

    @JvmStatic
    external fun nativeCreateEncoder(bitrate: Int): Long

    @JvmStatic
    external fun nativeDestroyEncoder(handle: Long)

    @JvmStatic
    external fun nativeEncode(handle: Long, pcm48kLe: ByteArray, frameSamples: Int): ByteArray?

    @JvmStatic
    external fun nativeCreateDecoder(): Long

    @JvmStatic
    external fun nativeDestroyDecoder(handle: Long)

    @JvmStatic
    external fun nativeDecode(handle: Long, packet: ByteArray?): ByteArray?
}

class MuseOpusEncoder(bitrate: Int = 32000) : Closeable {
    companion object {
        const val SAMPLE_RATE = 48000
        const val FRAME_SAMPLES = 960 // 20 ms @ 48 kHz
        const val FRAME_BYTES = FRAME_SAMPLES * 2
    }

    private val lock = Any()
    private var handle: Long = MuseOpusNative.nativeCreateEncoder(bitrate)

    init {
        if (handle == 0L) {
            throw IllegalStateException("Failed to create native Opus encoder")
        }
    }

    fun encode(pcm48k20ms: ByteArray): ByteArray = synchronized(lock) {
        check(handle != 0L) { "OpusEncoder is closed" }
        MuseOpusNative.nativeEncode(handle, pcm48k20ms, FRAME_SAMPLES)
            ?: throw IllegalStateException("opus_encode failed")
    }

    override fun close() = synchronized(lock) {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            MuseOpusNative.nativeDestroyEncoder(h)
        }
    }
}

class MuseOpusDecoder : Closeable {
    private val lock = Any()
    private var handle: Long = MuseOpusNative.nativeCreateDecoder()

    init {
        if (handle == 0L) {
            throw IllegalStateException("Failed to create native Opus decoder")
        }
    }

    fun decode(packet: ByteArray?): ByteArray = synchronized(lock) {
        check(handle != 0L) { "OpusDecoder is closed" }
        MuseOpusNative.nativeDecode(handle, packet)
            ?: throw IllegalStateException("opus_decode failed")
    }

    override fun close() = synchronized(lock) {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            MuseOpusNative.nativeDestroyDecoder(h)
        }
    }
}

/** 24 kHz -> 48 kHz linear interpolation upsampler matching muse-gadget-sdk voice_audio.py. */
class Pcm24To48Upsampler {
    private var prevSample: Int = 0

    fun feed(pcm24kLe: ByteArray): ByteArray {
        val count = pcm24kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val out = ByteArray(count * 4)
        var prev = prevSample
        var inPos = 0
        var outPos = 0
        val inEnd = count * 2
        while (inPos < inEnd) {
            val cur = ((pcm24kLe[inPos].toInt() and 0xFF) or (pcm24kLe[inPos + 1].toInt() shl 8)).toShort().toInt()
            inPos += 2
            val mid = (prev + cur) shr 1
            out[outPos] = (mid and 0xFF).toByte()
            out[outPos + 1] = ((mid ushr 8) and 0xFF).toByte()
            out[outPos + 2] = (cur and 0xFF).toByte()
            out[outPos + 3] = ((cur ushr 8) and 0xFF).toByte()
            outPos += 4
            prev = cur
        }
        prevSample = prev
        return out
    }
}

/** 48 kHz -> 24 kHz Hann-windowed low-pass FIR decimator matching muse-gadget-sdk voice_audio.py. */
class Pcm48To24Downsampler {
    companion object {
        private const val TAP_COUNT = 64
        private const val HISTORY = 128
        private const val HISTORY_MASK = HISTORY - 1

        internal val TAPS: DoubleArray = run {
            val count = TAP_COUNT
            val cutoff = 0.45
            val mid = (count - 1) / 2.0
            val raw = DoubleArray(count) { k ->
                val offset = k - mid
                val angle = PI * cutoff * offset
                val sinc = sin(angle) / angle
                val win = 0.5 * (1.0 - cos(2.0 * PI * k / (count - 1)))
                sinc * win
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[count - 1 - i] / sum }
        }
    }

    // Mirrored ring buffer (2 * HISTORY = 256) allows contiguous 4-output batched sweeps without wrap checks.
    private val history = DoubleArray(HISTORY * 2)
    private var writeIndex = 0
    private var parity = 1

    fun reset() {
        history.fill(0.0)
        writeIndex = 0
        parity = 1
    }

    fun feed(pcm48kLe: ByteArray): ByteArray {
        require(pcm48kLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val count = pcm48kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val outSamples = (count + 1 - parity) ushr 1
        val outBytes = ByteArray(outSamples * 2)
        val hist = history
        val taps = TAPS
        var inPos = 0
        var outPos = 0
        var slot = writeIndex
        var p = parity
        var remaining = count

        // Align so parity == 1 (next pair of inputs emits on the second sample).
        if (remaining > 0 && p == 0) {
            val sample = ((pcm48kLe[inPos].toInt() and 0xFF) or (pcm48kLe[inPos + 1].toInt() shl 8)).toShort().toDouble()
            inPos += 2
            hist[slot] = sample
            hist[slot + HISTORY] = sample
            slot = (slot + 1) and HISTORY_MASK
            val base = (slot - TAP_COUNT) and HISTORY_MASK
            var acc = 0.0
            for (t in 0 until TAP_COUNT) acc += hist[base + t] * taps[t]
            val s = round(acc).toInt().coerceIn(-32768, 32767)
            outBytes[outPos] = (s and 0xFF).toByte()
            outBytes[outPos + 1] = ((s ushr 8) and 0xFF).toByte()
            outPos += 2
            p = 1
            remaining--
        }

        // Batched 8-in -> 4-out pass: shares tap loads 4x and runs 4 independent FMA chains while
        // preserving exact left-to-right IEEE-754 summation order for every output sample.
        while (remaining >= 8) {
            val base = (slot + 2 - TAP_COUNT) and HISTORY_MASK
            for (k in 0 until 8) {
                val sample = ((pcm48kLe[inPos].toInt() and 0xFF) or (pcm48kLe[inPos + 1].toInt() shl 8)).toShort().toDouble()
                inPos += 2
                hist[slot] = sample
                hist[slot + HISTORY] = sample
                slot = (slot + 1) and HISTORY_MASK
            }
            var acc0 = 0.0
            var acc1 = 0.0
            var acc2 = 0.0
            var acc3 = 0.0
            // Note: TAPS[0] and TAPS[63] are exact 0.0 (Hann endpoints); starting at 1..62 is bit-identical.
            var t = 1
            while (t < TAP_COUNT - 1) {
                val tap = taps[t]
                val b = base + t
                acc0 += hist[b] * tap
                acc1 += hist[b + 2] * tap
                acc2 += hist[b + 4] * tap
                acc3 += hist[b + 6] * tap
                t++
            }
            val s0 = round(acc0).toInt().coerceIn(-32768, 32767)
            val s1 = round(acc1).toInt().coerceIn(-32768, 32767)
            val s2 = round(acc2).toInt().coerceIn(-32768, 32767)
            val s3 = round(acc3).toInt().coerceIn(-32768, 32767)
            outBytes[outPos] = (s0 and 0xFF).toByte()
            outBytes[outPos + 1] = ((s0 ushr 8) and 0xFF).toByte()
            outBytes[outPos + 2] = (s1 and 0xFF).toByte()
            outBytes[outPos + 3] = ((s1 ushr 8) and 0xFF).toByte()
            outBytes[outPos + 4] = (s2 and 0xFF).toByte()
            outBytes[outPos + 5] = ((s2 ushr 8) and 0xFF).toByte()
            outBytes[outPos + 6] = (s3 and 0xFF).toByte()
            outBytes[outPos + 7] = ((s3 ushr 8) and 0xFF).toByte()
            outPos += 8
            remaining -= 8
        }

        while (remaining > 0) {
            val sample = ((pcm48kLe[inPos].toInt() and 0xFF) or (pcm48kLe[inPos + 1].toInt() shl 8)).toShort().toDouble()
            inPos += 2
            hist[slot] = sample
            hist[slot + HISTORY] = sample
            slot = (slot + 1) and HISTORY_MASK
            if (p == 0) {
                val base = (slot - TAP_COUNT) and HISTORY_MASK
                var acc = 0.0
                for (t in 0 until TAP_COUNT) acc += hist[base + t] * taps[t]
                val s = round(acc).toInt().coerceIn(-32768, 32767)
                outBytes[outPos] = (s and 0xFF).toByte()
                outBytes[outPos + 1] = ((s ushr 8) and 0xFF).toByte()
                outPos += 2
            }
            p = p xor 1
            remaining--
        }
        writeIndex = slot
        parity = p
        return outBytes
    }
}
