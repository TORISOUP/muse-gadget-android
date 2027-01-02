package jp.nuits.muse.rtc

import jp.nuits.muse.audio.AndroidMic24kCapture
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

class PcmResamplerTest {
    private fun pcm(vararg samples: Int) = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        .apply { samples.forEach { putShort(it.toShort()) } }.array()

    @Test fun impulseMatchesVoiceAudioAcrossOddBoundaries() {
        // voice_audio.Pcm48To24.feed, one 32000 sample followed by 63 zeros.
        val expected = pcm(-1, 4, -5, -4, 33, -88, 171, -278, 394, -496, 553, -520, 329, 169,
            -1535, 13222, 5757, -2744, 1711, -1087, 646, -327, 108, 26, -92, 108, -92, 64, -35, 13, -3, 0)
        val converter = Pcm48To24Downsampler()
        assertArrayEquals(byteArrayOf(), converter.feed(pcm(32000)))
        assertArrayEquals(expected, converter.feed(ByteArray(42)) + converter.feed(ByteArray(84)))
        assertThrows(IllegalArgumentException::class.java) { converter.feed(byteArrayOf(0)) }

        // Reset restores identical cold-start output after arbitrary non-zero history and odd parity.
        converter.feed(pcm(12000, -9000, 4500))
        converter.reset()
        assertArrayEquals(byteArrayOf(), converter.feed(pcm(32000)))
        assertArrayEquals(expected, converter.feed(ByteArray(42)) + converter.feed(ByteArray(84)))
    }

    @Test fun mirroredRingMatchesReferenceDecimatorBitForBitAndProduce24kSkipsAllRates() {
        val input = ByteBuffer.allocate(3_840 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until 3_840) {
                val v = 9_500.0 * sin(2 * PI * 850.0 * i / 48_000) + 4_200.0 * cos(2 * PI * 5_200.0 * i / 48_000)
                putShort(v.toInt().coerceIn(-32768, 32767).toShort())
            }
        }.array()

        // Direct reference convolution against TAPS
        val refHistory = DoubleArray(63)
        var refParity = 1
        fun refFeed(chunk: ByteArray): ByteArray {
            val count = chunk.size / 2
            val inBuf = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
            val combined = DoubleArray(refHistory.size + count)
            System.arraycopy(refHistory, 0, combined, 0, refHistory.size)
            for (i in 0 until count) combined[refHistory.size + i] = inBuf.short.toDouble()
            val out = ShortArray((count + 1) / 2)
            var outCount = 0
            var idx = refParity
            while (idx < count) {
                var acc = 0.0
                for (t in Pcm48To24Downsampler.TAPS.indices) acc += combined[idx + t] * Pcm48To24Downsampler.TAPS[t]
                out[outCount++] = round(acc).toInt().coerceIn(-32768, 32767).toShort()
                idx += 2
            }
            refParity = idx - count
            System.arraycopy(combined, count, refHistory, 0, refHistory.size)
            return ByteArray(outCount * 2).also { b ->
                val ob = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                for (j in 0 until outCount) ob.putShort(out[j])
            }
        }

        val fast = Pcm48To24Downsampler()
        val steps = listOf(6, 774, 1_920, 310, input.size - 3_010)
        var offset = 0
        for (len in steps) {
            val slice = input.copyOfRange(offset, offset + len)
            assertArrayEquals(refFeed(slice), fast.feed(slice))
            offset += len
        }

        // producePcm24k skips resampling across 16/24/48 kHz when produce24k=false and resets cleanly on resume.
        val dec = Pcm48To24Downsampler()
        val up = Pcm16To24()
        val frame48 = input.copyOfRange(0, 3_840)
        val frame24 = input.copyOfRange(0, 1_920)
        val frame16 = input.copyOfRange(0, 1_280)
        val cold48 = Pcm48To24Downsampler().feed(frame48)
        val cold16 = Pcm16To24().feed(frame16)

        val (first48, active48) = AndroidMic24kCapture.producePcm24k(frame48, true, dec, null, false)
        assertTrue(active48)
        assertArrayEquals(cold48, first48)
        val (skipped48, inactive48) = AndroidMic24kCapture.producePcm24k(frame48, false, dec, null, active48)
        assertFalse(inactive48)
        assertEquals(0, skipped48.size)
        val (resumed48, _) = AndroidMic24kCapture.producePcm24k(frame48, true, dec, null, inactive48)
        assertArrayEquals(cold48, resumed48)

        val (skipped24, inactive24) = AndroidMic24kCapture.producePcm24k(frame24, false, null, null, true)
        assertFalse(inactive24)
        assertEquals(0, skipped24.size)
        val (resumed24, active24) = AndroidMic24kCapture.producePcm24k(frame24, true, null, null, inactive24)
        assertTrue(active24)
        assertSame(frame24, resumed24)

        val (first16, active16) = AndroidMic24kCapture.producePcm24k(frame16, true, null, up, false)
        assertTrue(active16)
        assertArrayEquals(cold16, first16)
        val (skipped16, inactive16) = AndroidMic24kCapture.producePcm24k(frame16, false, null, up, active16)
        assertFalse(inactive16)
        assertEquals(0, skipped16.size)
        val (resumed16, _) = AndroidMic24kCapture.producePcm24k(frame16, true, null, up, inactive16)
        assertArrayEquals(cold16, resumed16)
    }

    @Test fun speechPassesWhileUltrasonicInputDoesNotFoldBack() {
        fun peak(hz: Int): Int {
            val wave = pcm(*IntArray(960) { (16000 * sin(2 * PI * hz * it / 48000)).toInt() })
            val output = ByteBuffer.wrap(Pcm48To24Downsampler().feed(wave)).order(ByteOrder.LITTLE_ENDIAN)
            return (32 until 480).maxOf { kotlin.math.abs(output.getShort(it * 2).toInt()) }
        }
        assertTrue(peak(1000) > 15500)
        assertTrue(peak(18000) < 20)
    }
}
