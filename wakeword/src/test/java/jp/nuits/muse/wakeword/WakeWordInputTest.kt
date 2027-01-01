package jp.nuits.muse.wakeword

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WakeWordInputTest {
    private class Detector(private val fireAt: Int = 1) : WakeDetector {
        var resets = 0
        var count = 0
        override fun reset() { resets++; count = 0 }
        override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean {
            assertEquals(pcm24k.size, frames)
            count++
            return count == fireAt
        }
    }

    @Test fun finiteAudioPausesAtCapacityAndRetainsTheLastSecondBeforeDetection() = runBlocking {
        val detector = Detector(26)
        val frames = ArrayDeque(List(2300) { ByteArray(1920) { _ -> it.toByte() } })
        val result = detector.listenForCalls({ frames.removeFirstOrNull() }, realtime = false) { input ->
            assertEquals(48000, input.preRollBytes)
            repeat(2350) { yield() }
            assertEquals(91 * 48000, input.backlogBytes())
            for (index in 1 until 2300) {
                val pcm = input.nextFrame()!!
                assertEquals(index.toByte(), pcm.first())
                assertEquals(1920, pcm.size)
            }
            assertNull(input.nextFrame())
            "remote_stop"
        }
        assertEquals("remote_stop", result)
        assertEquals(1, detector.resets)
        assertEquals(26, detector.count)
    }

    @Test fun liveCapturePreservesOrderUntilOverflowAndResetStartsClean() {
        val buffer = PreRollFrameBuffer(maxPreRollBytes = 0, maxStartupBytes = 8 * 1920)
        fun push(index: Int) = buffer.pushFrame(ByteArray(1920) { index.toByte() }, 0)
        fun read() = requireNotNull(buffer.pollTriggeredFrame()).first().toInt()

        buffer.startCapture()
        push(0)
        assertEquals(0, read())
        for (index in 1..8) push(index)
        assertEquals(1, read())
        push(9)
        for (index in 2..9) assertEquals(index, read())

        for (index in 10..17) push(index)
        assertThrows(WakeWordBacklogException::class.java) { push(18) }
        assertThrows(WakeWordBacklogException::class.java) { buffer.pollTriggeredFrame() }
        buffer.reset()
        buffer.startCapture()
        push(19)
        assertEquals(19, read())
        assertNull(buffer.pollTriggeredFrame())
    }

    @Test fun liveOverflowIsExplicitAndCannotTriggerAnotherCall() = runBlocking {
        val detector = Detector()
        val failure = runCatching {
            detector.listenForCalls({ ByteArray(1920) }, realtime = true) { input ->
                repeat(2300) { yield() }
                input.nextFrame()
                error("partial capture replayed")
            }
        }.exceptionOrNull()
        assertTrue(failure is WakeWordBacklogException)
        assertEquals(1, detector.resets)
    }

    @Test fun failedCleanupAndCancellationStopListeningAndNoWakeNeverInvokes() = runBlocking {
        val detector = Detector()
        val reason = detector.listenForCalls({ null }, false) { error("call before wake") }
        assertEquals("no_wake_word", reason)
        var calls = 0
        val refused = runCatching {
            detector.listenForCalls({ ByteArray(2) }, true) {
                if (++calls == 2) error("no ACK")
                "remote_end"
            }
        }.exceptionOrNull()
        assertEquals("no ACK", refused?.message)
        assertEquals(2, calls)
        assertEquals(3, detector.resets)
        val timedOut = runCatching {
            detector.listenForCalls({ awaitCancellation() }, true, 30) { error("unexpected") }
        }.exceptionOrNull()
        assertTrue(timedOut is TimeoutCancellationException)
        val cancelled = runCatching {
            detector.listenForCalls({ ByteArray(2) }, true) { throw CancellationException("stop") }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(5, detector.resets)
    }

    @Test fun disablingListeningCancelsTheWakeCallAndStopsCapture() = runBlocking {
        val detector = Detector()
        val started = CompletableDeferred<Unit>()
        var captureStopped = false
        var callStopped = false
        val listener = launch {
            detector.listenForCalls({
                if (detector.count == 0) ByteArray(2)
                else try { awaitCancellation() } finally { captureStopped = true }
            }, realtime = true) {
                started.complete(Unit)
                try { awaitCancellation() } finally { callStopped = true }
            }
        }
        withTimeout(2000) { started.await() }
        listener.cancelAndJoin()
        assertTrue(captureStopped)
        assertTrue(callStopped)
        assertEquals(1, detector.resets)
    }

    @Test fun detectorFailureDuringAdmissionNeverStartsCall() = runBlocking {
        val broken = object : WakeDetector {
            override fun reset() {}
            override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean = error("detector unavailable")
        }
        val failure = runCatching { broken.listenForCalls({ ByteArray(2) }, true) { error("admitted") } }.exceptionOrNull()
        assertEquals("detector unavailable", failure?.message)
    }

    @Test fun feedPcmDispatchesLittleEndianSamplesAcrossSupportedRates() {
        val seen = mutableListOf<Pair<Int, List<Short>>>()
        val multi = object : WakeDetector {
            override fun reset() {}
            override fun feed16k(pcm16k: ShortArray, frames: Int): Boolean {
                seen += 16000 to pcm16k.take(frames)
                return false
            }
            override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean {
                seen += 24000 to pcm24k.take(frames)
                return true
            }
            override fun feed48k(pcm48k: ShortArray, frames: Int): Boolean {
                seen += 48000 to pcm48k.take(frames)
                return false
            }
        }
        val bytes = byteArrayOf(0x34, 0x12, 0x80.toByte(), 0xff.toByte())
        assertFalse(multi.feedPcm(bytes, sampleRateHz = 16000))
        assertTrue(multi.feedPcm(bytes, sampleRateHz = 24000))
        assertFalse(multi.feedPcm(bytes, sampleRateHz = 48000))
        assertEquals(
            listOf(
                16000 to listOf(0x1234.toShort(), (-128).toShort()),
                24000 to listOf(0x1234.toShort(), (-128).toShort()),
                48000 to listOf(0x1234.toShort(), (-128).toShort()),
            ),
            seen,
        )
        assertThrows(IllegalArgumentException::class.java) { multi.feedPcm(byteArrayOf(1), sampleRateHz = 16000) }
        assertThrows(IllegalArgumentException::class.java) { multi.feedPcm(bytes, sampleRateHz = 44100) }
        val only24k = Detector()
        assertThrows(UnsupportedOperationException::class.java) { only24k.feedPcm(bytes, sampleRateHz = 16000) }
        assertThrows(UnsupportedOperationException::class.java) { only24k.feedPcm(bytes, sampleRateHz = 48000) }
    }

    @Test fun playbackSuppressionClearsPreRollAndResumesDetectionCleanly() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val detector = object : WakeDetector {
            private var suppressedState: Boolean = false
            override val isSuppressed: Boolean
                get() = suppressedState
            var fed = 0
            override fun reset() { suppressedState = false; fed = 0 }
            override fun setSuppressed(suppressed: Boolean) {
                if (suppressedState != suppressed) {
                    suppressedState = suppressed
                    fed = 0
                    transitions += suppressed
                }
            }
            override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean {
                assertFalse("detector must not be fed while suppressed", isSuppressed)
                return ++fed == 3
            }
        }
        // Frames 0..1 pre-playback, frames 2..4 during own-sound playback (suppressed), frames 5..8 post-playback.
        var index = 0
        val frames = ArrayDeque(List(9) { i -> ByteArray(1920) { i.toByte() } })
        val reason = detector.listenForCalls(
            source = { frames.removeFirstOrNull()?.also { index++ } },
            realtime = false,
            isSuppressed = { index in 3..5 },
        ) { input ->
            // Pre-roll from before/during playback was cleared; only post-playback frames 5, 6, 7 (3 * 1920 B) remain, followed by frame 8.
            assertEquals(3 * 1920, input.preRollBytes)
            val received = mutableListOf<Int>()
            while (true) {
                val pcm = input.nextFrame() ?: break
                received += pcm.first().toInt()
            }
            assertEquals(listOf(5, 6, 7, 8), received)
            "remote_stop"
        }
        assertEquals("remote_stop", reason)
        assertEquals(listOf(true, false), transitions)
    }

    @Test fun preRollFrameBufferPreservesPerFrameAutoGainScaleAcrossTrimAndPoll() {
        val buffer = PreRollFrameBuffer(maxPreRollBytes = 12, maxStartupBytes = 64)
        buffer.pushFrame(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), nowElapsedMs = 10L, autoGainScale = 4.066)
        buffer.pushFrame(byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16), nowElapsedMs = 50L, autoGainScale = 4.064)
        buffer.startCapture(includePreRoll = true)
        buffer.pushFrame(byteArrayOf(17, 18, 19, 20), nowElapsedMs = 90L, autoGainScale = 1.0)
        buffer.pushFrame(byteArrayOf(21, 22), nowElapsedMs = 130L, autoGainScale = Double.NaN)

        val first = requireNotNull(buffer.pollTriggeredBufferedFrame())
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), first.pcm)
        assertEquals(4.066, first.autoGainScale, 0.0)

        val second = requireNotNull(buffer.pollTriggeredBufferedFrame())
        assertArrayEquals(byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16), second.pcm)
        assertEquals(4.064, second.autoGainScale, 0.0)

        val third = requireNotNull(buffer.pollTriggeredBufferedFrame())
        assertArrayEquals(byteArrayOf(17, 18, 19, 20), third.pcm)
        assertEquals(1.0, third.autoGainScale, 0.0)

        val fourth = requireNotNull(buffer.pollTriggeredBufferedFrame())
        assertArrayEquals(byteArrayOf(21, 22), fourth.pcm)
        assertEquals(1.0, fourth.autoGainScale, 0.0)

        assertNull(buffer.pollTriggeredBufferedFrame())
    }

    @Test fun listenForCallsPropagatesPerFrameAutoGainScaleThroughWakeWordInput() = runBlocking {
        val detector = Detector(fireAt = 2)
        val scales = listOf(4.2, 3.8, 5.1, 1.5)
        var currentScale = 1.0
        var idx = 0
        val frames = ArrayDeque(List(4) { i -> ByteArray(1920) { i.toByte() } })
        val observed = mutableListOf<Pair<Int, Double>>()
        val reason = detector.listenForCalls(
            source = {
                val next = frames.removeFirstOrNull()
                if (next != null) currentScale = scales[idx++]
                next
            },
            realtime = false,
            autoGainScale = { currentScale },
        ) { input ->
            while (true) {
                val pcm = input.nextFrame() ?: break
                observed += pcm.first().toInt() to input.autoGainScale
            }
            "remote_stop"
        }
        assertEquals("remote_stop", reason)
        assertEquals(listOf(0 to 4.2, 1 to 3.8, 2 to 5.1, 3 to 1.5), observed)
    }
}
