package jp.nuits.muse.audio

import org.junit.Assert.*
import org.junit.Test

class SoundPlayTest {
    @Test fun onlyVmPathsAndNoQueryInjection() {
        assertEquals("/fs/raw/work/a%20b%3F%23%25%E9%9F%B3.mp3", soundPath("/work/a b?#%音.mp3"))
        for (path in listOf("/", "", "../a", "/x/../y", "x\\..\\y", "x\n", "音".repeat(86))) {
            assertThrows(IllegalArgumentException::class.java) { soundPath(path) }
        }
    }

    @Test fun playbackEchoGuardHoldsThroughAcousticTailAndLocalChimes() {
        val guard = PlaybackEchoGuard(echoTailMs = 220L)
        assertFalse(guard.isActive(busy = false, nowElapsedMs = 0L))
        assertTrue(guard.isActive(busy = true, nowElapsedMs = 1_000L))
        assertTrue(guard.isActive(busy = false, nowElapsedMs = 1_219L))
        assertFalse(guard.isActive(busy = false, nowElapsedMs = 1_220L))

        val fakePlayer = object : SoundPlayer {
            var current = SoundPlayer.State.IDLE
            override val state get() = current
            override val interruptions = 0L
            override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit) = 0
        }
        fakePlayer.current = SoundPlayer.State.BUSY
        assertTrue(guard.isActive(fakePlayer, nowElapsedMs = 2_000L))
        fakePlayer.current = SoundPlayer.State.IDLE
        assertTrue(guard.isActive(fakePlayer, nowElapsedMs = 2_219L))
        assertFalse(guard.isActive(fakePlayer, nowElapsedMs = 2_220L))

        guard.suppressFor(durationMs = 340L, nowElapsedMs = 3_000L)
        assertTrue(guard.isActive(fakePlayer, nowElapsedMs = 3_339L))
        assertFalse(guard.isActive(fakePlayer, nowElapsedMs = 3_340L))

        guard.suppressFor(durationMs = 500L, nowElapsedMs = 4_000L)
        guard.clear()
        assertFalse(guard.isActive(fakePlayer, nowElapsedMs = 4_010L))
        assertThrows(IllegalArgumentException::class.java) { PlaybackEchoGuard(-1L) }
    }

    @Test fun audioCapturedDuringASoundIsSuppressedHoweverLateItIsRead() {
        val guard = PlaybackEchoGuard(echoTailMs = 220L)
        guard.isActive(busy = true, nowElapsedMs = 1_000L) // The sound ends here; its tail lasts until 1,220.
        assertFalse(guard.isActive(player = null, nowElapsedMs = 1_250L))
        // Read at 1,250 with 300 ms latency: captured 910..950, while the sound still played.
        assertTrue(guard.overlaps(null, captureStartElapsedMs = 910L, nowElapsedMs = 1_250L))
        assertTrue(guard.overlaps(null, captureStartElapsedMs = 1_219L, nowElapsedMs = 1_560L))
        assertFalse(guard.overlaps(null, captureStartElapsedMs = 1_220L, nowElapsedMs = 1_560L))
    }
}
