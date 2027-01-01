package jp.nuits.muse.rtc

import jp.nuits.muse.audio.AndroidMic24kCapture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class Pcm16To24Test {
    private fun tone(hz: Double, samples: Int, rate: Int = 16_000, amp: Double = 8_000.0): ByteArray {
        val b = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) b.putShort((amp * sin(2 * PI * hz * i / rate)).toInt().toShort())
        return b.array()
    }

    private fun shorts(b: ByteArray): DoubleArray {
        val s = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return DoubleArray(s.remaining()) { s.get(it).toDouble() }
    }

    private fun fit(x: DoubleArray, hz: Double): Pair<Double, Double> {
        val from = 200
        var c = 0.0
        var s = 0.0
        for (i in from until x.size) {
            c += x[i] * cos(2 * PI * hz * i / 24_000)
            s += x[i] * sin(2 * PI * hz * i / 24_000)
        }
        val n = (x.size - from).toDouble()
        c *= 2 / n
        s *= 2 / n
        var rest = 0.0
        for (i in from until x.size) {
            val e = x[i] - (c * cos(2 * PI * hz * i / 24_000) + s * sin(2 * PI * hz * i / 24_000))
            rest += e * e
        }
        return sqrt(c * c + s * s) to sqrt(rest / n)
    }

    @Test fun eachTwentyMillisecondFrameBecomesExactlyOne() {
        val r = Pcm16To24()
        repeat(5) { assertEquals(960, r.feed(ByteArray(640)).size) }
    }

    @Test fun chunkingDoesNotChangeTheOutput() {
        val input = tone(1_000.0, 1_600)
        val whole = Pcm16To24().feed(input)
        val r = Pcm16To24()
        val parts = listOf(2, 640, 34, 1_200, input.size - 1_876).fold(0 to ByteArray(0)) { (at, acc), len ->
            (at + len) to (acc + r.feed(input.copyOfRange(at, at + len)))
        }.second
        assertArrayEquals(whole, parts)
    }

    @Test fun polyphaseMatchesPrototypeReferenceBitForBitAndResetsCleanly() {
        val input = ByteBuffer.allocate(2_400 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until 2_400) {
                val v = 9_000.0 * sin(2 * PI * 740.0 * i / 16_000) + 5_500.0 * cos(2 * PI * 3_100.0 * i / 16_000)
                putShort(v.toInt().coerceIn(-32768, 32767).toShort())
            }
        }.array()

        // Reference direct prototype convolution
        val refHistory = DoubleArray(128)
        var inTotal = 0L
        var outTotal = 0L
        val inBuf = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
        val refOut = ShortArray(2_400 * 3 / 2 + 2)
        var produced = 0
        repeat(2_400) {
            refHistory[(inTotal % 128).toInt()] = inBuf.short.toDouble()
            inTotal++
            while (true) {
                val p = 2 * outTotal - 144
                val last = Math.floorDiv(p + 144, 3L)
                if (last > inTotal - 1) break
                val first = Math.floorDiv(p - 144 + 2, 3L)
                var acc = 0.0
                var j = maxOf(first, 0L)
                while (j <= last) {
                    acc += Pcm16To24.TAPS[(3 * j - p + 144).toInt()] * refHistory[(j % 128).toInt()]
                    j++
                }
                refOut[produced++] = kotlin.math.round(acc).toInt().coerceIn(-32768, 32767).toShort()
                outTotal++
            }
        }
        val expected = ByteArray(produced * 2).also { b ->
            val ob = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            for (k in 0 until produced) ob.putShort(refOut[k])
        }

        val fast = Pcm16To24()
        val actual = fast.feed(input)
        assertArrayEquals(expected, actual)

        // Reset restores identical cold-start output even after arbitrary prior history.
        fast.feed(tone(1_200.0, 321))
        fast.reset()
        assertArrayEquals(expected, fast.feed(input))
    }

    @Test fun speechBandTonesPassCleanly() {
        for (hz in listOf(300.0, 1_000.0, 3_000.0, 6_000.0, 7_000.0, 7_350.0)) {
            val (amp, rest) = fit(shorts(Pcm16To24().feed(tone(hz, 4_000))), hz)
            assertEquals("gain at $hz Hz", 8_000.0, amp, 450.0)
            assertTrue("leftover at $hz Hz: $rest", rest < 8_000.0 / 300)
        }
    }

    @Test fun theMicrophonesOwnRateIsUsedWhenItCanBe() {
        assertEquals(16000, AndroidMic24kCapture.captureRateFor(16000))
        assertEquals(48000, AndroidMic24kCapture.captureRateFor(48000))
        assertEquals(24000, AndroidMic24kCapture.captureRateFor(24000))
        assertEquals(24000, AndroidMic24kCapture.captureRateFor(44100))
        assertEquals(24000, AndroidMic24kCapture.captureRateFor(null))

        // Auto-detection probes when deviceRate is null, and skips probing when explicitly specified.
        assertEquals(16000, AndroidMic24kCapture.resolveDeviceRate(null) { 16000 })
        assertEquals(48000, AndroidMic24kCapture.resolveDeviceRate(null) { 48000 })
        assertEquals(24000, AndroidMic24kCapture.resolveDeviceRate(null) { null })
        var probed = false
        assertEquals(24000, AndroidMic24kCapture.resolveDeviceRate(24000) { probed = true; 16000 })
        assertTrue(!probed)
    }

    @Test fun captureDefersMicrophoneProbeAndAudioRecordUntilFirstRead() {
        var probed = false
        val capture = AndroidMic24kCapture().also {
            it.probeNativeRate = {
                probed = true
                16000
            }
        }
        assertTrue(!probed)
        assertEquals(null, capture.deviceRate)
        assertEquals(1.0, capture.autoGainScale, 0.0)
        assertEquals(0.0, capture.gainDb, 0.0)
        assertEquals(0L, capture.inputLatencyMs)
        capture.gainDb = 6.0
        assertEquals(6.0, capture.gainDb, 0.0)
        assertEquals(6.0, capture.appliedGainDb, 0.0)
        capture.close()
        assertTrue(!probed)

        val explicit = AndroidMic24kCapture(deviceRate = 16000)
        assertEquals(16000, explicit.deviceRate)
        explicit.close()

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            AndroidMic24kCapture(deviceRate = 44100)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            AndroidMic24kCapture(gainDb = 40.0)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            AndroidMic24kCapture(highPassHz = 900.0)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            AndroidMic24kCapture(inputLatencyMs = -1L)
        }
    }
}
