package jp.nuits.muse.protocol

import jp.nuits.muse.audio.MicPcmConditioner
import jp.nuits.muse.rtc.Pcm16To24
import jp.nuits.muse.rtc.Pcm24To48Upsampler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class SpeechActivityTest {
    private val rate = 16000
    private val frameSamples16k = 640 // 40 ms

    private fun noiseFrame16k(rms: Double, rng: java.util.Random, dc: Double = -500.0): ByteArray {
        val out = ByteArray(frameSamples16k * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until frameSamples16k) {
            val v = (dc + rms * rng.nextGaussian()).roundToInt().coerceIn(-32768, 32767)
            buf.put(i, v.toShort())
        }
        return out
    }

    private fun coloredNoiseFrames16k(
        frames: Int,
        rms: Double,
        brown: Boolean,
        seed: Long,
        dc: Double = -500.0,
    ): List<ByteArray> {
        val total = frames * frameSamples16k
        val raw = DoubleArray(total)
        val rng = java.util.Random(seed)
        if (brown) {
            var acc = 0.0
            for (i in 0 until total) {
                acc = 0.98 * acc + rng.nextGaussian()
                raw[i] = acc
            }
        } else {
            var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var b3 = 0.0; var b4 = 0.0; var b5 = 0.0; var b6 = 0.0
            for (i in 0 until total) {
                val w = rng.nextGaussian()
                b0 = 0.99886 * b0 + w * 0.0555179
                b1 = 0.99332 * b1 + w * 0.0750759
                b2 = 0.96900 * b2 + w * 0.1538520
                b3 = 0.86650 * b3 + w * 0.3104856
                b4 = 0.55000 * b4 + w * 0.5329522
                b5 = -0.7616 * b5 - w * 0.0168980
                raw[i] = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362
                b6 = w * 0.115926
            }
        }
        val curRms = sqrt(raw.sumOf { it * it } / total)
        val scale = rms / curRms
        return List(frames) { f ->
            val out = ByteArray(frameSamples16k * 2)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val base = f * frameSamples16k
            for (i in 0 until frameSamples16k) {
                val v = (dc + raw[base + i] * scale).roundToInt().coerceIn(-32768, 32767)
                buf.put(i, v.toShort())
            }
            out
        }
    }

    private fun frame(samples: (Int) -> Double, frameIndex: Int, dc: Double = -500.0): ByteArray {
        val out = ByteArray(frameSamples16k * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until frameSamples16k) {
            val v = dc + samples(frameIndex * frameSamples16k + i)
            buf.put(i, v.roundToInt().coerceIn(-32768, 32767).toShort())
        }
        return out
    }

    /**
     * Voiced syllables (280 ms of every 440 ms): pitch glides around 195 Hz and the formant moves
     * from vowel to vowel. Unit RMS over the voiced part, silence in between.
     */
    private fun speech(sample: Int): Double {
        val t = sample.toDouble() / rate
        val syllable = (t / 0.44).toInt()
        val at = t - syllable * 0.44
        if (at > 0.28) return 0.0
        val f0 = 195.0 + 25.0 * sin(2.0 * PI * 1.4 * t)
        val phase = 2.0 * PI * 195.0 * t - 25.0 / 1.4 * kotlin.math.cos(2.0 * PI * 1.4 * t)
        val formant = listOf(700.0, 350.0, 1100.0, 500.0)[syllable % 4] + 400.0 * at
        var sum = 0.0
        var power = 0.0
        for (h in 1..14) {
            val weight = 1.0 / (1.0 + ((h * f0 - formant) / 150.0).let { it * it }) + 0.05
            sum += weight * sin(h * phase)
            power += weight * weight / 2.0
        }
        return sin(PI * at / 0.28) * sqrt(2.0) * sum / sqrt(power)
    }

    private data class Heard(val app: Long?, val video: Long?, val noSpeechAt: Long?)

    /** Runs captured frames through automatic gain, both call paths and the SDK wake guard. */
    private fun listen(autoGain: Boolean, frames: Int, frameMs: Int = 40, raw: (Int) -> ByteArray): Heard {
        val conditioner = MicPcmConditioner(sampleRateHz = rate, autoGain = autoGain)
        val upsampler = Pcm16To24()
        val video = Pcm24To48Upsampler()
        val app = SpeechActivity()
        val videoApp = SpeechActivity()
        val mic = MicInput(threshold = 0, collectStats = false)
        mic.armWake(preRollBytes = 0)
        var appAt: Long? = null
        var videoAt: Long? = null
        var noSpeechAt: Long? = null
        var position = 0L
        for (f in 0 until frames) {
            val captured = upsampler.feed(conditioner.process(raw(f)))
            val scale = conditioner.lastFrameAutoGainScale
            for (at in captured.indices step frameMs * 48) {
                val pcm = captured.copyOfRange(at, at + frameMs * 48)
                position += pcm.size
                val now = position / 48
                val sent = mic.prepare(pcm, eof = false, now = now, autoGainScale = scale)
                if (app.update(sent.unboosted24k) && appAt == null) appAt = now
                mic.sent(sent, eof = false, position = position - pcm.size)
                if (mic.noSpeech && noSpeechAt == null) noSpeechAt = now
            }
            val pcm48 = video.feed(captured)
            for (at in pcm48.indices step 1920) {
                val part = SpeechActivity.unboosted24k(pcm48.copyOfRange(at, at + 1920), scale, 48000)
                if (videoApp.update(part) && videoAt == null) videoAt = position / 48
            }
        }
        return Heard(appAt, videoAt, noSpeechAt)
    }

    /** One second of a 12 RMS room, then [sound] on top of it. */
    private fun inRoom(sound: (Int) -> Double, room: Double = 12.0, seed: Long = 42L): (Int) -> ByteArray {
        val rng = java.util.Random(seed)
        return { f -> frame({ i -> room * rng.nextGaussian() + if (f < 25) 0.0 else sound(i - 25 * frameSamples16k) }, f) }
    }

    private fun tone(hz: Double, i: Int) = sqrt(2.0) * sin(2.0 * PI * hz * i / rate)

    /** Odd harmonics, as from a piezo buzzer. */
    private fun square(hz: Double, i: Int) = (1..7 step 2).sumOf { sin(2.0 * PI * hz * it * i / rate) / it } * 1.3

    @Test fun levelsAreReadBeforeAutomaticGain() {
        val pcm = byteArrayOf(0x90.toByte(), 1, 0x90.toByte(), 1) // 400, 400
        assertEquals(listOf(400.0, 400.0), SpeechActivity.unboosted24k(pcm).toList())
        assertEquals(listOf(100.0), SpeechActivity.unboosted24k(pcm, 4.0, 48000).toList())
        assertEquals(400.0, SpeechActivity.unboosted24k(pcm, Double.NaN).first(), 0.0)
    }

    @Test fun roomNoiseIsNeverSpeechHoweverItsLevelSteps() {
        val rooms = listOf(
            listOf(12.0, 12.0), listOf(12.0, 75.0), listOf(24.0, 60.0), listOf(24.0, 100.0), listOf(70.0, 150.0),
            listOf(80.0, 140.0), listOf(12.0, 140.0), listOf(12.0, 120.0, 250.0), listOf(12.0, 60.0, 125.0, 240.0),
        )
        for (levels in rooms) for (kind in listOf("white", "pink", "brown")) for (autoGain in listOf(false, true)) for (seed in 42L..43L) {
            // Each level lasts a second and the last one stays, below the official 300 RMS.
            val white = java.util.Random(seed)
            val source = if (kind == "white") null
            else coloredNoiseFrames16k(150, 1_000.0, brown = kind == "brown", seed = seed, dc = 0.0)
            val heard = listen(autoGain, 150) { f ->
                val level = levels[minOf(f / 25, levels.lastIndex)]
                if (source == null) return@listen noiseFrame16k(level, white)
                val samples = ByteBuffer.wrap(source[f]).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                frame({ i -> samples.get(i - f * frameSamples16k) * level / 1_000.0 }, f)
            }
            val label = "$kind $levels autoGain=$autoGain seed=$seed"
            assertEquals(label, Heard(null, null, 5_000L), heard)
        }
    }

    @Test fun tonesBeepsAndTheirSequencesAreNotSpeech() {
        val sounds = mutableMapOf<String, (Int) -> Double>()
        for (hz in listOf(60, 120, 300, 420, 600, 800, 1000, 1500, 3000, 4000)) {
            sounds["$hz Hz"] = { i -> tone(hz.toDouble(), i) }
            sounds["$hz Hz beeps"] = { i -> if (i % 8000 < 3200) tone(hz.toDouble(), i) else 0.0 }
        }
        for (hz in listOf(100, 120)) sounds["$hz Hz buzz"] = { i ->
            (1..20).sumOf { sin(2.0 * PI * hz * it * i / rate) } / sqrt(10.0)
        }
        for ((a, b) in listOf(800.0 to 1000.0, 440.0 to 880.0, 523.0 to 659.0)) {
            val hz = { i: Int, step: Int -> if (i / step % 2 == 0) a else b }
            sounds["$a/$b Hz beeps in turn"] = { i -> if (i % 8000 < 3200) tone(hz(i, 8000), i) else 0.0 }
            sounds["$a/$b Hz short beeps"] = { i -> if (i % 3200 < 1600) tone(hz(i, 3200), i) else 0.0 }
            sounds["$a/$b Hz without a gap"] = { i -> tone(hz(i, 4000), i) }
            sounds["$a/$b Hz buzzer"] = { i -> if (i % 8000 < 3200) square(hz(i, 8000), i) else 0.0 }
        }
        sounds["three-note chime"] = { i ->
            tone(listOf(523.0, 659.0, 784.0)[i / 6400 % 3], i) * kotlin.math.exp(-(i % 6400) / 4000.0)
        }
        sounds["fan tone"] = { i -> tone(600.0, i) * (1.0 + 0.5 * sin(2.0 * PI * 4.0 * i / rate)) }
        for ((name, sound) in sounds) for (level in listOf(75.0, 150.0)) for (autoGain in listOf(false, true)) {
            val heard = listen(autoGain, 150, raw = inRoom({ i -> level * sound(i) }))
            assertEquals("$name at $level RMS autoGain=$autoGain", Heard(null, null, 5_000L), heard)
        }
    }

    @Test fun quietSyllablesAreSpeechOnEveryPath() {
        for ((room, voice) in listOf(12.0 to 45.0, 12.0 to 55.0, 12.0 to 78.0, 12.0 to 135.0, 24.0 to 78.0, 24.0 to 99.0, 24.0 to 155.0, 70.0 to 150.0, 80.0 to 140.0)) {
            val heard = listen(autoGain = true, frames = 150, raw = inRoom({ i -> voice * speech(i) }, room))
            val label = "$voice RMS over $room"
            assertTrue("$label app=${heard.app}", heard.app in 1_001L..2_500L)
            assertTrue("$label video=${heard.video}", heard.video in 1_001L..2_500L)
            assertNull("$label wake guard", heard.noSpeechAt)
        }
    }

    @Test fun theFrameSizeOfTheSourceDoesNotChangeTheResult() {
        val sounds = mapOf<String, (Int) -> Double>(
            "quiet voice" to { i -> 55.0 * speech(i) },
            "faint voice" to { i -> 35.0 * speech(i) },
            "one syllable" to { i -> if (i < 5000) 60.0 * speech(i) else 0.0 },
            "beeps in turn" to { i -> if (i % 8000 < 3200) 75.0 * tone(if (i / 8000 % 2 == 0) 800.0 else 1000.0, i) else 0.0 },
        )
        for ((name, sound) in sounds) for (room in listOf(12.0, 24.0)) for (autoGain in listOf(false, true)) {
            val whole = listen(autoGain, 150, raw = inRoom(sound, room))
            for (frameMs in listOf(10, 20)) {
                val split = listen(autoGain, 150, frameMs, inRoom(sound, room))
                val label = "$name over $room in $frameMs ms frames autoGain=$autoGain"
                assertEquals(label, whole.noSpeechAt, split.noSpeechAt)
                assertEquals(label, whole.app == null, split.app == null)
                // A shorter frame can only report the same window sooner.
                whole.app?.let { assertTrue(label, it - split.app!! in 0L..30L) }
            }
        }
        // Loud noise on the official 300 RMS rule: 10 ms peaks above it must not count either.
        for (frameMs in listOf(10, 20, 40)) for (seed in 42L..45L) {
            val rng = java.util.Random(seed)
            val heard = listen(autoGain = false, frames = 150, frameMs = frameMs) { noiseFrame16k(270.0, rng) }
            assertEquals("270 RMS in $frameMs ms frames", 5_000L, heard.noSpeechAt)
        }
    }

    @Test fun aLoudBurstCountsOnlyWhereALaterSilenceCanUndoIt() {
        // 200 ms of unvoiced sound out of a 100 RMS room, as speech lost in noise looks.
        val rng = java.util.Random(1L)
        val heard = listen(autoGain = true, frames = 150, raw = inRoom({ i -> if (i in 8000 until 11200) 300.0 * rng.nextGaussian() * 0.8 else 0.0 }, 100.0))
        assertTrue("app=${heard.app}", heard.app in 1_500L..2_000L)
        assertEquals(5_000L, heard.noSpeechAt)
    }

    @Test fun soundBeforeAResetIsNotCarriedOver() {
        val upsampler = Pcm16To24()
        val voiced = List(8) { f -> SpeechActivity.unboosted24k(upsampler.feed(frame({ i -> 360.0 * speech(i + 640) }, f, dc = 0.0))) }
        val activity = SpeechActivity()
        assertTrue(voiced.map(activity::update).any { it })
        activity.reset()
        assertFalse(activity.update(voiced[3]))
        activity.reset()
        assertFalse(activity.update(voiced[4]))
    }

    @Test fun thePreRollDoesNotLendItsLastFramesToTheWakeGuard() {
        val upsampler = Pcm16To24()
        val voiced = List(8) { f -> upsampler.feed(frame({ i -> 360.0 * speech(i + 640) }, f, dc = 0.0)) }
        val silence = ByteArray(1920)
        // 1 s of pre-roll, then [after] voiced frames, then silence.
        fun noSpeechAt(beforeBoundary: Int, after: Int): Long? {
            val mic = MicInput(threshold = 0, collectStats = false)
            mic.armWake(preRollBytes = 48_000)
            for (f in 0 until 160) {
                val pcm = if (f in 25 - beforeBoundary until 25 + after) voiced[f - 25 + beforeBoundary] else silence
                mic.sent(mic.prepare(pcm, eof = false, now = f * 40L, autoGainScale = 2.0), eof = false, position = f * 1920L)
                if (mic.noSpeech) return (f - 24) * 40L
            }
            return null
        }
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 0, after = 1))
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 1, after = 1))
        assertEquals(5_000L, noSpeechAt(beforeBoundary = 5, after = 1))
        assertNull(noSpeechAt(beforeBoundary = 0, after = 6))
    }
}
