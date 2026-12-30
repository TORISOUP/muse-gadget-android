package jp.nuits.muse.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class MicPcmConditionerTest {
    private fun encode(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return out
    }

    private fun decode(pcmLe: ByteArray): ShortArray {
        val out = ShortArray(pcmLe.size / 2)
        ByteBuffer.wrap(pcmLe).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun sineWithDc(rate: Int, count: Int, hz: Double, amp: Double, dc: Double = 0.0): ByteArray =
        encode(ShortArray(count) { i ->
            (dc + amp * sin(2.0 * PI * hz * i / rate)).roundToInt().coerceIn(-32768, 32767).toShort()
        })

    private fun steadyAmplitude(samples: ShortArray, rate: Int, hz: Double, skip: Int = 800): Double {
        var c = 0.0
        var s = 0.0
        val n = (samples.size - skip).toDouble()
        for (i in skip until samples.size) {
            val v = samples[i].toDouble()
            c += v * cos(2.0 * PI * hz * i / rate)
            s += v * sin(2.0 * PI * hz * i / rate)
        }
        c *= 2.0 / n
        s *= 2.0 / n
        return sqrt(c * c + s * s)
    }

    @Test fun bypassWhenHighPassDisabledAndUnityGainDoesNotMutateInput() {
        val raw = sineWithDc(rate = 16000, count = 640, hz = 1000.0, amp = 4000.0, dc = -750.0)
        val snapshot = raw.copyOf()
        val conditioner = MicPcmConditioner(sampleRateHz = 16000, highPassHz = 0.0, gainDb = 0.0)
        val out = conditioner.process(raw)
        assertArrayEquals(snapshot, raw)
        assertArrayEquals(snapshot, out)
    }

    @Test fun removesDcOffsetWithoutStartupSpikeAndAmplifiesQuietSpeechBand() {
        val rate = 16000
        // Quiet speech (amplitude 250 ~ -42 dBFS) riding on a -1500 DC offset, boosted by +18 dB (~7.94x).
        val input = sineWithDc(rate = rate, count = 4800, hz = 1000.0, amp = 250.0, dc = -1500.0)
        val conditioner = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 18.0)
        val out = decode(conditioner.process(input))

        // First sample must not produce an amplified -1500 * 7.94 = -11915 DC step click;
        // sample 1 reflects only the amplified 1 kHz sine slope (250 * sin(pi/8) * 0.97 * 7.94 ~ 739).
        assertEquals(0, out[0].toInt())
        assertEquals(739.0, out[1].toDouble(), 25.0)

        val steadyMean = (1600 until out.size).sumOf { out[it].toDouble() } / (out.size - 1600)
        assertTrue("steady DC mean should vanish, got $steadyMean", abs(steadyMean) < 5.0)

        val amp1k = steadyAmplitude(out, rate, 1000.0)
        assertEquals(250.0 * 7.943282, amp1k, 40.0)

        // Low-frequency rumble (20 Hz) is attenuated strongly relative to 1 kHz.
        val rumble = decode(
            MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 0.0)
                .process(sineWithDc(rate = rate, count = 4800, hz = 20.0, amp = 4000.0))
        )
        assertTrue("20 Hz rumble should drop below 30%, got ${steadyAmplitude(rumble, rate, 20.0)}",
            steadyAmplitude(rumble, rate, 20.0) < 1100.0)
    }

    @Test fun chunkBoundariesMatchWholeStreamAndLiveGainChangesStayClickFree() {
        val input = sineWithDc(rate = 24000, count = 2400, hz = 650.0, amp = 500.0, dc = 900.0)
        val whole = MicPcmConditioner(sampleRateHz = 24000, highPassHz = 80.0, gainDb = 12.0).process(input)

        val chunked = MicPcmConditioner(sampleRateHz = 24000, highPassHz = 80.0, gainDb = 12.0)
        var offset = 0
        var acc = ByteArray(0)
        for (step in listOf(2, 6, 34, 960, 1920, input.size)) {
            if (offset >= input.size) break
            val end = minOf(input.size, offset + step)
            acc += chunked.process(input.copyOfRange(offset, end))
            offset = end
        }
        if (offset < input.size) acc += chunked.process(input.copyOfRange(offset, input.size))
        assertArrayEquals(whole, acc)

        // Changing gain live on a constant DC input must not inject a step transient.
        val dcOnly = encode(ShortArray(640) { 2000 })
        val dynamic = MicPcmConditioner(sampleRateHz = 16000, highPassHz = 80.0, gainDb = 6.0)
        dynamic.process(dcOnly)
        dynamic.gainDb = 24.0
        val afterStep = decode(dynamic.process(dcOnly))
        assertTrue(afterStep.all { abs(it.toInt()) <= 1 })
        dynamic.reset()
        assertEquals(24.0, dynamic.gainDb, 0.0)
    }

    @Test fun softLimiterBoundsPeaksSmoothlyAndRejectsInvalidArguments() {
        val rate = 16000
        // Loud close-talk speech (amplitude 12000) under +15 dB gain (~5.62x -> 67480 linear peak).
        val loud = sineWithDc(rate = rate, count = 3200, hz = 500.0, amp = 12000.0)
        val cond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, gainDb = 15.0)
        val soft = decode(cond.process(loud))
        val maxAbs = soft.maxOf { abs(it.toInt()) }
        assertTrue("peak bounded within int16: $maxAbs", maxAbs in 30000..32767)

        // Compare 5th harmonic (2500 Hz) against hard clipping at +/-32767: soft limiting reduces splatter.
        val hard = ShortArray(soft.size) { i ->
            (12000.0 * 5.623413 * sin(2.0 * PI * 500.0 * i / rate)).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        val h5Soft = steadyAmplitude(soft, rate, 2500.0)
        val h5Hard = steadyAmplitude(hard, rate, 2500.0)
        assertTrue("soft limiter 5th harmonic ($h5Soft) < hard clip ($h5Hard)", h5Soft < h5Hard)

        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, highPassHz = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, highPassHz = 500.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, gainDb = 40.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, gainDb = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, autoGain = true, maxAutoGainDb = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { MicPcmConditioner(16000, autoGain = true, maxAutoGainDb = 30.0) }
        assertThrows(IllegalArgumentException::class.java) { cond.process(byteArrayOf(0)) }
    }

    private fun rmsOf(samples: ShortArray, from: Int = 0, to: Int = samples.size): Double {
        var sumSq = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / (to - from))
    }

    @Test fun autoGainBoostsQuietFarFieldSpeechWhileKeepingIdleNoiseBelowActivityGate() {
        val rate = 16000
        // Echo Show 5 profile: 0.6 s of idle room noise (~24 RMS, peak ~34) + DC offset,
        // followed by 1.2 s of quiet far-field speech (~180 RMS, peak ~255).
        val idleSamples = 9600
        val speechSamples = 19200
        val raw = ShortArray(idleSamples + speechSamples) { i ->
            val dc = -600.0
            val idle = 34.0 * sin(2.0 * PI * 420.0 * i / rate)
            val speech = if (i >= idleSamples) 255.0 * sin(2.0 * PI * 1100.0 * i / rate) else 0.0
            (dc + idle + speech).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        val input = encode(raw)

        val auto = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        val out = decode(auto.process(input))

        // Settled idle noise stays strictly below SpeechActivity's 120 RMS threshold (target ceiling ~95 RMS).
        val boostedIdleRms = rmsOf(out, from = 4800, to = idleSamples)
        assertTrue("boosted idle RMS ($boostedIdleRms) should settle in 75..105 (< 120 gate)", boostedIdleRms in 75.0..105.0)

        // Quiet speech (~180 raw RMS) is lifted > 3.4x into > 620 RMS without pumping down across the 1.2 s phrase.
        val earlySpeechRms = rmsOf(out, from = idleSamples + 800, to = idleSamples + 4800)
        val lateSpeechRms = rmsOf(out, from = idleSamples + speechSamples - 4000, to = idleSamples + speechSamples)
        assertTrue("early speech RMS ($earlySpeechRms) should exceed 620", earlySpeechRms > 620.0)
        assertTrue("late speech RMS ($lateSpeechRms) should stay steady within 10% of early ($earlySpeechRms)",
            abs(lateSpeechRms - earlySpeechRms) < earlySpeechRms * 0.10)
        assertTrue("appliedGainDb (${auto.appliedGainDb}) should reflect ~11-12 dB auto boost",
            auto.appliedGainDb in 10.5..13.0)

        // Chunk-boundary invariance across arbitrary read sizes.
        val chunked = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        var off = 0
        var joined = ByteArray(0)
        val steps = intArrayOf(4, 30, 640, 1280, 1920)
        var s = 0
        while (off < input.size) {
            val len = minOf(steps[s % steps.size], input.size - off)
            joined += chunked.process(input.copyOfRange(off, off + len))
            off += len
            s++
        }
        assertArrayEquals(encode(out), joined)
    }

    @Test fun autoGainStaysUnityOnHotMicDucksLoudCloseSpeechAndPreservesHardwareMuteZeros() {
        val rate = 16000
        // 1. Hot mic whose idle noise is already ~140 RMS (> 95 ceiling) stays at 0 dB auto boost.
        val hotIdle = sineWithDc(rate = rate, count = 8000, hz = 500.0, amp = 198.0)
        val hotCond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        hotCond.process(hotIdle)
        assertEquals(0.0, hotCond.appliedGainDb, 0.05)

        // 2. Quiet-floor mic (idle ~20 RMS -> ~+13.5 dB boost) hit by sudden loud close-talk speech (amp 16000):
        // ducks immediately below SOFT_KNEE_AMPLITUDE without clipping, then recovers after speech ends.
        val quietCond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        quietCond.process(sineWithDc(rate = rate, count = 8000, hz = 400.0, amp = 28.0))
        val preGainDb = quietCond.appliedGainDb
        assertTrue("expected > 12 dB boost on quiet mic, got $preGainDb", preGainDb > 12.0)

        val loudOut = decode(quietCond.process(sineWithDc(rate = rate, count = 3200, hz = 700.0, amp = 16000.0)))
        val maxLoud = loudOut.maxOf { abs(it.toInt()) }
        assertTrue("loud close speech ducked cleanly without hard clipping: $maxLoud", maxLoud in 25000..27000)
        // Once loud speech ends, auto-gain recovers back to the room's > 12 dB sensitivity without noise-floor pollution.
        quietCond.process(sineWithDc(rate = rate, count = 8000, hz = 400.0, amp = 28.0))
        assertTrue("expected recovery > 12 dB after loud speech, got ${quietCond.appliedGainDb}",
            quietCond.appliedGainDb > 12.0)

        // 3. Hardware mic mute (all-zero PCM) decays to exact zero bytes quickly and freezes auto-gain
        // at the pre-mute room gain (~8.1 dB) instead of ramping up to +15 dB on digital zeros.
        val modCond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        modCond.process(sineWithDc(rate = rate, count = 9600, hz = 400.0, amp = 53.0))
        val gainBeforeMute = modCond.appliedGainDb
        assertTrue("expected moderate ~8 dB room boost, got $gainBeforeMute", gainBeforeMute in 7.5..8.7)
        modCond.process(ByteArray(1600)) // 50 ms HPF tail decay
        val mutedFrame = modCond.process(ByteArray(16000)) // 0.5 s of hardware-muted zeros
        assertTrue("muted frame must be exact all-zero bytes for hardware-mute detection",
            mutedFrame.all { it == 0.toByte() })
        assertEquals(gainBeforeMute, modCond.appliedGainDb, 0.25)
    }

    @Test fun sustainedAmbientElevationRelevelsAfterHoldAndTapImpulseRecoversWithinSettle() {
        val rate = 16000
        val cond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        cond.process(sineWithDc(rate = rate, count = 9600, hz = 420.0, amp = 34.0)) // ~24 RMS -> ~+12 dB
        val quietRoomScale = cond.autoGainScale
        assertTrue("expected ~4x quiet-room autoGainScale, got $quietRoomScale", quietRoomScale > 3.5)

        // Finger-tap spike (20 ms full-scale 32767 transient) followed by remaining 180 ms of 200 ms settle window:
        // auto-gain recovers close to room sensitivity before the 3 s speech test begins.
        val tap20ms = encode(ShortArray(320) { i -> if (i % 2 == 0) 32767 else -32767 })
        cond.process(tap20ms)
        cond.process(sineWithDc(rate = rate, count = 2880, hz = 420.0, amp = 34.0)) // 180 ms settle
        assertTrue(
            "expected recovery > 3.0x after 200 ms tap settle, got ${cond.autoGainScale}",
            cond.autoGainScale > 3.0,
        )

        // Sustained > 2.5x ambient jump (e.g. fan turning on at ~78 RMS) holds during the initial 1.5 s speech guard,
        // then smoothly re-levels back toward TARGET_NOISE_CEILING_RMS (~95 RMS) over the next few seconds.
        val fanStep = sineWithDc(rate = rate, count = rate * 6, hz = 420.0, amp = 110.0)
        val fanOut = decode(cond.process(fanStep))
        val settledFanRms = rmsOf(fanOut, from = rate * 5, to = rate * 6)
        assertTrue("sustained new ambient floor should settle back near ceiling (< 115), got $settledFanRms",
            settledFanRms < 115.0)
    }

    @Test fun lastFrameAutoGainScaleTracksEffectivePerFrameBoostDuringMidFrameDucking() {
        val rate = 16000
        val cond = MicPcmConditioner(sampleRateHz = rate, highPassHz = 80.0, autoGain = true)
        cond.process(sineWithDc(rate = rate, count = 9600, hz = 420.0, amp = 34.0)) // ~24 RMS -> ~4x

        // 40 ms frame: first 20 ms quiet ambient (amplified ~4x), second 20 ms sudden peak that ducks live gain to ~1x.
        val mixed = ShortArray(640) { i ->
            val amp = if (i < 320) 100.0 else 28000.0
            (amp * sin(2.0 * PI * 420.0 * i / rate)).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        val out = decode(cond.process(encode(mixed)))
        val outRms = rmsOf(out)
        val rawRms = rmsOf(mixed)
        val effective = cond.lastFrameAutoGainScale
        // Effective scale stays >= 1.0 and tracks actual frame energy ratio rather than the post-duck endpoint alone.
        assertTrue("effective scale ($effective) should be >= 1.0", effective >= 1.0)
        assertEquals(rawRms, outRms / effective, rawRms * 0.15)
    }
}
