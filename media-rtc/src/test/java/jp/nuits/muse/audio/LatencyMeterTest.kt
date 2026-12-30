package jp.nuits.muse.audio

import jp.nuits.muse.protocol.RealtimeVoiceCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LatencyMeterTest {
    @Test fun usesTheFallbackUntilTheDeviceReportsAndKeepsTheLastGoodValue() {
        val meter = LatencyMeter(fallbackMs = 40L, everyMs = 0L)
        assertEquals(40L, meter.value { null })
        assertEquals(120L, meter.value { 120L })
        assertEquals(120L, meter.value { null })
        assertEquals(120L, meter.value { error("device gone") })
    }

    @Test fun clampsToTheDeviceLatencyCap() {
        val meter = LatencyMeter(fallbackMs = 0L, everyMs = 0L)
        assertEquals(RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS, meter.value { 99_999L })
        assertEquals(0L, meter.value { -5L })
    }

    @Test fun readsTheDeviceAtMostOncePerInterval() {
        val meter = LatencyMeter(fallbackMs = 0L, everyMs = 60_000L)
        var reads = 0
        repeat(5) { meter.value { reads++; 10L } }
        assertEquals(1, reads)
    }

    @Test fun framesConvertToMilliseconds() {
        assertEquals(100L, LatencyMeter.framesMs(4_800L, 2_400L, 24_000))
        assertEquals(50L, LatencyMeter.framesMs(4_800L, 2_400L, 48_000))
    }

    @Test fun captureEndIsFixedAtTheReadAndUnknownForUntimedBacklog() {
        assertEquals(980L, captureEndMs(timestampMs = 980L, fixedLatencyMs = null, readEndMs = 990L, blockedMs = 0L))
        // Rounding cannot put the end of a frame after it was read.
        assertEquals(990L, captureEndMs(timestampMs = 991L, fixedLatencyMs = null, readEndMs = 990L, blockedMs = 40L))
        assertEquals(870L, captureEndMs(timestampMs = 980L, fixedLatencyMs = 120L, readEndMs = 990L, blockedMs = 0L))
        assertEquals(990L, captureEndMs(timestampMs = null, fixedLatencyMs = null, readEndMs = 990L, blockedMs = 15L))
        assertNull(captureEndMs(timestampMs = null, fixedLatencyMs = null, readEndMs = 990L, blockedMs = 14L))
        assertNull(captureEndMs(timestampMs = 0L, fixedLatencyMs = null, readEndMs = 60_000L, blockedMs = 0L))
    }

    @Test fun backlogWithoutATimestampStaysOldUntilTheReaderHasCaughtUp() {
        val clock = CaptureClock(startedMs = 700L)
        // Nothing is known yet: the first frames can be as old as the recording.
        assertEquals(700L, clock.earliestStart(endMs = null, durationMs = 40L))
        assertEquals(740L, clock.earliestStart(endMs = null, durationMs = 40L))
        // A known end corrects it, and unknown frames continue from there.
        assertEquals(920L, clock.earliestStart(endMs = 960L, durationMs = 40L))
        val guard = PlaybackEchoGuard(220L)
        guard.isActive(busy = true, nowElapsedMs = 1_000L) // The sound was last heard playing at 1,000 ms.
        val excluded = List(8) { guard.overlaps(null, clock.earliestStart(null, 40L), nowElapsedMs = 1_280L) }
        assertEquals(List(7) { true } + false, excluded) // 960..1,200 may hold the sound or its echo.
        // Reading live again gives an end, and audio after the echo passes at once.
        assertEquals(1_300L, clock.earliestStart(endMs = 1_340L, durationMs = 40L))
        assertEquals(1_300L, CapturedPcmFrame(ByteArray(1920), ByteArray(1280), 16_000, captureEndElapsedMs = 1_340L).earliestStartElapsedMs)
        assertNull(CapturedPcmFrame(ByteArray(1920), ByteArray(1280), 16_000).earliestStartElapsedMs)
    }
}
