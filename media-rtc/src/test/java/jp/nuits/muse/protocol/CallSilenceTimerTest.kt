package jp.nuits.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSilenceTimerTest {
    @Test fun configuredLimitsAreIndependentOfPhase() {
        val ticks = mutableListOf<Int>()
        val timer = CallSilenceTimer(CallSilenceConfig(3000, 5000, 7000)) { ticks.add(it) }
        for (i in 0..2) assertFalse(timer.expired(false, i * 1000L))
        assertEquals(listOf(3, 2, 1), ticks)
        assertTrue(timer.expired(false, 3000))
        timer.reply("Really?")
        timer.expired(true, 4000)
        timer.expired(false, 5000)
        assertFalse(timer.expired(false, 11999))
        assertTrue(timer.expired(false, 12000))
        timer.speech()
        timer.expired(false, 13000)
        assertTrue(timer.expired(false, 18000))
    }

    @Test fun positiveLimitsRequired() {
        for (bad in listOf(0L, -1L)) {
            assertTrue(runCatching { CallSilenceConfig(initialTimeoutMs = bad) }.isFailure)
            assertTrue(runCatching { CallSilenceConfig(normalTimeoutMs = bad) }.isFailure)
            assertTrue(runCatching { CallSilenceConfig(questionTimeoutMs = bad) }.isFailure)
        }
    }

    private val shown = mutableListOf<Int>()
    private val timer = CallSilenceTimer { shown.add(it) }

    @Test fun noSpeechEndsAfterSevenSeconds() {
        for (second in 0..6) assertFalse(timer.expired(false, second * 1000L))
        assertEquals(listOf(5, 4, 3, 2, 1), shown)
        assertTrue(timer.expired(false, 7000))
    }

    @Test fun busyTimeDoesNotConsumeReplyWindow() {
        timer.reply("おはようございます。")
        assertFalse(timer.expired(true, 0))
        assertFalse(timer.expired(true, 60_000))
        assertFalse(timer.expired(false, 61_000))
        assertFalse(timer.expired(false, 75_999))
        assertTrue(timer.expired(false, 76_000))
    }

    @Test fun questionWaitsThirtySeconds() {
        for (text in listOf("どうですか？", "Ready? ", "始めましょうか。")) {
            timer.reply(text)
            assertFalse(timer.expired(false, 0))
            assertFalse(timer.expired(false, 29_999))
            assertTrue(timer.expired(false, 30_000))
        }
    }

    @Test fun speechAndNewReplyCancelCountdown() {
        timer.expired(false, 0)
        timer.expired(false, 6000)
        timer.speech()
        assertFalse(timer.expired(false, 7000))
        timer.expired(false, 17_000)
        assertFalse(timer.expired(true, 18_000))
        assertEquals(listOf(1, 0, 5, 0), shown)
    }

    @Test fun externalBusyPredicatePausesCountdownAndResetsWindow() {
        var playingSound = false
        val ticks = mutableListOf<Int>()
        val soundAware = CallSilenceTimer(isBusy = { playingSound }) { ticks.add(it) }
        soundAware.expired(false, 0)
        soundAware.expired(false, 6_000) // 1s left in initial 7s window
        playingSound = true
        assertFalse(soundAware.expired(false, 6_500)) // pauses, resets countdown to 0, promotes INITIAL -> NORMAL (15s)
        assertFalse(soundAware.expired(false, 31_500)) // 25s sound effect continues past 15s without expiring
        playingSound = false
        assertFalse(soundAware.expired(false, 32_000)) // 15s normal window starts at 32_000
        assertFalse(soundAware.expired(false, 46_999))
        assertTrue(soundAware.expired(false, 47_000))
        assertEquals(listOf(1, 0, 1), ticks)
    }
}
