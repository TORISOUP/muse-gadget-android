package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.MicInput
import jp.nuits.muse.protocol.SpeechActivity
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.protocol.monotonicMs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import kotlin.math.sqrt

/** A 24 kHz source can split a 20 ms Opus frame at any sample boundary. */
internal class VideoInput(
    threshold: Int,
    private val trackSpeech: Boolean = true,
    private val halfDuplex: Boolean = true,
) {
    private val mic = MicInput(threshold, false, trackIdleActivity = !trackSpeech)

    suspend fun pump(
        source: VoicePcmSource,
        realtime: Boolean,
        gated: () -> Boolean,
        level: (Int, Boolean) -> Unit,
        onActive: () -> Unit = {},
        send: (ByteArray) -> Unit,
    ): Nothing {
        val activity = if (trackSpeech) SpeechActivity() else null
        val upsampler = Pcm24To48Upsampler()
        val silence = ByteArray(MuseOpusEncoder.FRAME_BYTES)
        val pending = ByteArray(silence.size)
        var filled = 0
        var pendingOutSumSq = 0.0
        var pendingRawSumSq = 0.0
        var lastScale = 1.0
        var deadline = monotonicMs().toDouble()

        suspend fun pace(frame: ByteArray, eof: Boolean = false) {
            currentCoroutineContext().ensureActive()
            send(frame)
            val backlog = if (realtime && !eof) source.backlogBytes() else null
            if (realtime && !eof && backlog == null) return
            val step = if (backlog != null && backlog > RealtimeVoiceCall.FRAME_BYTES) {
                20.0 / RealtimeVoiceCall.CATCH_UP_RATE
            } else 20.0
            deadline += step
            if (backlog != null) deadline = maxOf(deadline, monotonicMs() - 20.0)
            delay((deadline - monotonicMs()).toLong().coerceAtLeast(0L))
        }

        suspend fun emit() {
            val effectiveScale = if (pendingRawSumSq > 0.0) {
                maxOf(1.0, sqrt(pendingOutSumSq / pendingRawSumSq))
            } else {
                lastScale
            }
            pendingOutSumSq = 0.0
            pendingRawSumSq = 0.0
            if (realtime && gated()) {
                mic.gated(pending)
                activity?.reset()
                pace(silence)
                return
            }
            while (!realtime && gated()) {
                mic.gated(pending)
                activity?.reset()
                pace(silence)
            }
            val pcmCopy = pending.copyOf()
            val frame = mic.prepare(
                pcmCopy,
                eof = false,
                now = monotonicMs(),
                autoGainScale = effectiveScale,
                sampleRateHz = 48000,
            )
            if (frame.active) onActive()
            level(frame.rms, activity?.update(frame.unboosted24k) == true)
            pace(frame.pcm)
            mic.sent(frame)
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val pcm = source.nextFrame() ?: break
            require(pcm.size in 2..RealtimeVoiceCall.FRAME_BYTES && pcm.size % 2 == 0) { "Expected a 24 kHz PCM16 frame" }
            val scale = SpeechActivity.normalizeScale(source.autoGainScale)
            lastScale = scale
            val invScaleSq = 1.0 / (scale * scale)
            val upsampled = upsampler.feed(pcm)
            var at = 0
            while (at < upsampled.size) {
                val count = minOf(upsampled.size - at, pending.size - filled)
                upsampled.copyInto(pending, filled, at, at + count)
                var sliceSumSq = 0.0
                var bi = at
                val end = at + count
                while (bi < end) {
                    val sample = ((upsampled[bi].toInt() and 0xff) or (upsampled[bi + 1].toInt() shl 8)).toShort().toDouble()
                    sliceSumSq += sample * sample
                    bi += 2
                }
                pendingOutSumSq += sliceSumSq
                pendingRawSumSq += sliceSumSq * invScaleSq
                filled += count
                at += count
                if (filled == pending.size) {
                    emit()
                    filled = 0
                }
            }
            if (realtime && source.backlogBytes() == null) {
                // Let cancellation and playback run between buffered captures in full duplex (#1012).
                if (!halfDuplex) yield()
                deadline = monotonicMs().toDouble()
            }
        }
        if (filled != 0) {
            pending.fill(0, filled)
            emit()
        }
        // Silence after EOF keeps the return channel alive until the peer replies.
        deadline = monotonicMs().toDouble()
        while (true) pace(silence, eof = true)
    }
}
