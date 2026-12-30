package jp.nuits.muse.rtc

import android.os.SystemClock
import android.util.Log
import jp.nuits.muse.audio.AndroidPcm24kTrack
import org.junit.Test
import org.junit.Assert.assertEquals

/** Silent hardware comparison. No microphone, network, volume change or account required. */
class VideoQueueDeviceTest {
    @Test
    fun testQueueOnDevice() {
        for (trial in 1..3) {
            for (buffered in listOf(false, true)) compare(trial, buffered)
        }
    }

    private fun compare(trial: Int, buffered: Boolean) {
        val frame = ByteArray(960)
        val playback = VideoAudioPlayback(true, SystemClock::elapsedRealtime)
        AndroidPcm24kTrack().use { sink ->
            val start = SystemClock.elapsedRealtime()
            var deadline = start
            var arrived = 0
            var sent = 0
            var min = Int.MAX_VALUE
            val limit = 300
            while (true) {
                val now = SystemClock.elapsedRealtime()
                check(now - start < 10000) { "stalled audio output" }
                // 20 ms packets, delayed bursts every second. Never reorder packets.
                while (arrived < limit && now >= start + arrived * 20 +
                    (if (arrived % 50 == 25) 60 else 0)) {
                    arrived++
                    if (buffered) playback.enqueue(frame)
                }
                if (buffered) {
                    val wait = playback.pump(sink, true)
                    if (wait == 0L) sent++ else SystemClock.sleep(wait)
                } else if (sent < arrived && sink.queuedBytes + frame.size <= sink.queueCapacityBytes) {
                    sink.writePcm(frame)
                    sent++
                    deadline = maxOf(deadline + 20, now - 200)
                    SystemClock.sleep(maxOf(0, deadline - SystemClock.elapsedRealtime()))
                } else {
                    SystemClock.sleep(10)
                    deadline = SystemClock.elapsedRealtime()
                }
                if (sent > 10 && sent < limit) min = minOf(min, sink.queuedBytes)
                if (sent == limit) break
            }
            while (sink.queuedBytes > 0 && SystemClock.elapsedRealtime() - start < 10000) SystemClock.sleep(5)
            assertEquals(0, sink.queuedBytes)
            assertEquals(limit, sent)
            Log.i("VideoQueueTest", "trial=$trial buffered=$buffered frames=$sent minBytes=$min")
        }
    }
}
