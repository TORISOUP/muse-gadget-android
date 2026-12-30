package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.VoicePcmSink
import org.junit.Assert.*
import org.junit.Test

class VideoAudioPlaybackTest {
    private var now = 1000L
    private val player = VideoAudioPlayback(true) { now }
    private val speech = ByteArray(960) { 3 }
    private val quiet = ByteArray(960)
    private var writes = 0
    private val sink = object : VoicePcmSink {
        override var queueCapacityBytes = 15360
        override var queuedBytes = 0
        override var outputLatencyMs = 0L
        override fun writePcm(pcm: ByteArray): Int {
            writes++
            if (queueCapacityBytes == 0) return 0
            check(queuedBytes + pcm.size <= queueCapacityBytes)
            queuedBytes += pcm.size
            return queuedBytes
        }
        override fun flushPcm() = queuedBytes.also { queuedBytes = 0 }
    }

    private fun advance(ms: Long) {
        now += ms
        sink.queuedBytes = maxOf(0, sink.queuedBytes - ms.toInt() * 48)
    }

    @Test fun primeAndRefillWithoutSleepingBetweenWrites() {
        repeat(3) {
            player.enqueue(speech)
            assertTrue(player.pump(sink, true) > 0)
            advance(20)
        }
        assertEquals(0, writes)
        player.enqueue(speech)
        repeat(4) { assertEquals(0L, player.pump(sink, true)) }
        assertEquals(3840, sink.queuedBytes)
        advance(60)
        assertEquals(960, sink.queuedBytes)
        repeat(3) { player.enqueue(speech) }
        repeat(3) { assertEquals(0L, player.pump(sink, true)) }
        assertEquals(3840, sink.queuedBytes)
    }

    @Test fun shortTailAndRebufferHaveBoundedWait() {
        repeat(2) {
            player.enqueue(speech)
            advance(79)
            assertEquals(1L, player.pump(sink, true))
            advance(1)
            assertEquals(0L, player.pump(sink, true))
            advance(120)
        }
        assertEquals(2, writes)
    }

    @Test fun fullSinkAndInterruption() {
        repeat(5) { player.enqueue(speech) }
        sink.queuedBytes = sink.queueCapacityBytes
        assertTrue(player.pump(sink, true) > 0)
        assertTrue(player.playing(now))
        player.reset()
        sink.flushPcm()
        assertFalse(player.speaking(30))
        assertTrue(player.pump(sink, true) > 0)
        assertEquals(0, writes)
    }

    @Test fun quietFramesDoNotExtendTheMicrophoneGuard() {
        sink.outputLatencyMs = 10
        player.enqueue(speech)
        advance(80)
        player.pump(sink, true)
        advance(15)
        player.enqueue(quiet)
        player.pump(sink, true)
        advance(215)
        assertFalse(player.playing(now))
        assertTrue(player.speaking(20))
        advance(819)
        assertTrue(player.speaking(20))
        advance(1)
        assertFalse(player.speaking(20))
    }

    @Test fun speechResumingAfterAnEightHundredMillisecondPauseKeepsInputClosed() {
        player.enqueue(speech)
        advance(80)
        player.pump(sink, true)
        advance(820)
        assertTrue(player.speaking(0))
        player.enqueue(speech)
        advance(80)
        player.pump(sink, true)
        advance(1019)
        assertTrue(player.speaking(0))
        advance(1)
        assertFalse(player.speaking(0))
    }

    @Test fun fullDuplexHasNoExtraGuard() {
        val full = VideoAudioPlayback(false) { now }
        full.enqueue(speech)
        advance(80)
        full.pump(sink, true)
        advance(220)
        assertFalse(full.speaking(50))
    }

    @Test fun finiteAndUnbufferedOutputRetainPacing() {
        player.enqueue(speech)
        assertEquals(20L, player.pump(sink, false))
        advance(20)
        sink.queueCapacityBytes = 0
        player.enqueue(speech)
        assertEquals(20L, player.pump(sink, true))
        assertEquals(2, writes)
    }

    @Test fun lateBurstUsesRemainingOutputAndKeepsSpeechActive() {
        repeat(4) { player.enqueue(speech) }
        repeat(4) { player.pump(sink, true) }
        advance(100)
        player.enqueue(speech)
        assertTrue(player.pump(sink, true) > 0)
        advance(80)
        player.pump(sink, true)
        advance(400)
        assertTrue(player.speaking(0))
        player.enqueue(speech)
        assertTrue(player.speaking(0))
        player.reset()
        assertFalse(player.speaking(0))
    }

    @Test fun steadyStreamRespectsCapacityAndPreservesEveryFrame() {
        sink.queueCapacityBytes = 3840
        repeat(100) {
            player.enqueue(speech)
            while (player.pump(sink, true) == 0L) { /* fill available capacity */ }
            if (it >= 3) assertEquals(3840, sink.queuedBytes)
            advance(20)
        }
        assertEquals(100, writes)
        assertEquals(0L, player.dropped)
    }

    @Test fun boundedBacklogDropsOldestAudio() {
        player.enqueue(ByteArray(240000) { 3 })
        player.enqueue(quiet)
        assertEquals(1L, player.dropped)
        player.reset()
        assertFalse(player.playing(now))
    }
}
