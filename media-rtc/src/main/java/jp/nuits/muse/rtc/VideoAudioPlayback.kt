package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.monotonicMs
import jp.nuits.muse.protocol.safeDeviceLatencyMs
import java.util.ArrayDeque

/** All queue operations and writes are serialized with explicit interruption. */
internal class VideoAudioPlayback(
    private val halfDuplex: Boolean,
    private val clock: () -> Long = ::monotonicMs,
) {
    private companion object {
        const val BYTES_PER_MS = RealtimeVoiceCall.SAMPLE_RATE * 2 / 1000
        const val TARGET_MS = 80L
        const val MIC_GUARD_MS = 1000L - RealtimeVoiceCall.SETTLE_MS
    }

    private data class Frame(val pcm: ByteArray, val audible: Boolean, val received: Long)
    private val queue = ArrayDeque<Frame>()
    private var bytes = 0
    private var audibleFrames = 0
    private var generation = 0L
    private var writingAudible = false
    val speechEndMs: Long
        @Synchronized get() = (until - RealtimeVoiceCall.SETTLE_MS).coerceAtLeast(0)
    private var until = 0L
    private var pacingDeadline = 0L
    private var priming = true
    private var hadPending = false
    private var lastArrival = 0L
    private var maxGap = 0L
    private var rebuffers = 0

    fun diagnostics() = "maxDecodedGapMs=$maxGap rebuffers=$rebuffers"
    @Volatile var dropped = 0L
        private set

    @Synchronized
    fun enqueue(pcm: ByteArray) {
        val now = clock()
        if (lastArrival != 0L) maxGap = maxOf(maxGap, now - lastArrival)
        lastArrival = now
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + RealtimeVoiceCall.FRAME_BYTES, pcm.size)
            val part = pcm.copyOfRange(offset, end)
            while (bytes + part.size > RealtimeVoiceCall.MAX_PLAYBACK_BYTES) {
                remove()
                dropped++
            }
            val audible = RealtimeVoiceCall.pcmRms(part) > 300
            queue.addLast(Frame(part, audible, now))
            if (audible) audibleFrames++
            bytes += part.size
            offset = end
        }
    }

    private fun remove(): Frame = queue.removeFirst().also {
        bytes -= it.pcm.size
        if (it.audible) audibleFrames--
    }

    @Synchronized
    fun reset() {
        generation++
        writingAudible = false
        queue.clear()
        bytes = 0
        audibleFrames = 0
        until = 0L
        pacingDeadline = 0L
        hadPending = false
        priming = true
    }

    @Synchronized
    fun playing(now: Long) = writingAudible || audibleFrames > 0 || now < until

    @Synchronized
    fun speaking(inputLatencyMs: Long): Boolean {
        val now = clock()
        return playing(now) || halfDuplex && until > 0 && now < until + MIC_GUARD_MS + inputLatencyMs
    }

    /** Return the delay until the next write attempt. Zero permits a burst into a bounded sink. */
    fun pump(sink: VoicePcmSink, live: Boolean): Long {
        val now = clock()
        val capacity = sink.queueCapacityBytes
        val buffered = live && capacity > 0
        val started: Long
        val frame = synchronized(this) {
            started = generation
            val next = queue.peekFirst() ?: return 5L
            if (capacity > 0) {
                val pending = sink.queuedBytes.coerceAtLeast(0)
                if (pending + next.pcm.size > capacity) return 5L
                if (buffered) {
                    val target = minOf(capacity.toLong(), TARGET_MS * BYTES_PER_MS)
                    if (!priming && pending == 0 && hadPending) {
                        rebuffers++
                        priming = true
                    }
                    // Bound the wait from arrival, even for a single short final packet.
                    if (priming && pending == 0 && bytes < target && now - next.received < TARGET_MS)
                        return minOf(5L, TARGET_MS - (now - next.received))
                    if (pending >= target && now - next.received < TARGET_MS) return 5L
                }
            }
            remove().also { writingAudible = it.audible }
        }

        // Device I/O may block. Allow barge-in and watchdog checks during a write.
        try {
            val written = sink.writePcm(frame.pcm).coerceAtLeast(0)
            val end = clock()
            val latency = if (frame.audible) safeDeviceLatencyMs { sink.outputLatencyMs } else 0L
            synchronized(this) {
                if (started == generation) {
                    priming = false
                    hadPending = written > 0
                    val duration = frame.pcm.size.toLong() / BYTES_PER_MS
                    if (frame.audible) {
                        val held = if (capacity > 0) written.toLong() / BYTES_PER_MS else duration
                        until = maxOf(until, end + held + latency + RealtimeVoiceCall.SETTLE_MS)
                    }
                    if (buffered) return 0L
                    pacingDeadline = maxOf(pacingDeadline, now) + duration
                    return (pacingDeadline - end).coerceAtLeast(0)
                }
            }
            // An interrupted write may have reached the device after the initial flush.
            sink.flushPcm()
            return 5L
        } finally {
            synchronized(this) { writingAudible = false }
        }
    }
}
