package jp.nuits.muse.wakeword

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** A detected call's queued 24 kHz mono PCM. The input belongs to this call only. */
class WakeWordInput internal constructor(private val queue: PreRollFrameBuffer) {
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val room = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var done = false
    @Volatile private var failure: Throwable? = null
    @Volatile private var lastAutoGainScale: Double = 1.0
    val preRollBytes get() = queue.preRollBytesAtTrigger
    /** Automatic preamp scale paired with the most recent frame returned by [nextFrame]. */
    val autoGainScale: Double get() = lastAutoGainScale
    fun backlogBytes() = queue.backlogBytes()

    suspend fun nextFrame(): ByteArray? {
        while (true) {
            failure?.let { throw it }
            val ended = done
            val frame = queue.pollTriggeredBufferedFrame()
            if (frame != null) {
                lastAutoGainScale = frame.autoGainScale
                room.trySend(Unit)
                return frame.pcm
            }
            if (ended) {
                failure?.let { throw it }
                return null
            }
            changed.receive()
        }
    }

    internal suspend fun capture(
        detector: WakeDetector,
        source: suspend () -> ByteArray?,
        realtime: Boolean,
        wake: CompletableDeferred<Boolean>,
        isSuppressed: () -> Boolean = { false },
        autoGainScale: () -> Double = { 1.0 },
    ) {
        try {
            while (true) {
                val pcm = source() ?: break
                val scale = autoGainScale()
                if (!wake.isCompleted) {
                    val suppressed = isSuppressed()
                    detector.setSuppressed(suppressed)
                    if (suppressed) {
                        queue.reset()
                        yield()
                        continue
                    }
                    queue.pushFrame(pcm, 0, scale)
                    if (detector.feedPcm(pcm, sampleRateHz = 24000)) {
                        queue.startCapture()
                        wake.complete(true)
                    }
                } else {
                    if (realtime) queue.pushFrame(pcm, 0, scale)
                    else while (!queue.offer(pcm, 0, scale)) room.receive()
                    changed.trySend(Unit)
                }
                yield()
            }
        } catch (e: Throwable) {
            failure = e
            wake.completeExceptionally(e)
        } finally {
            done = true
            changed.trySend(Unit)
            wake.complete(false)
        }
    }
}

/**
 * Explicitly start local detection. Run a single WAV call, or listen again after each successful live call.
 * Open the current pairing and call inside [onWake]. Let call/cleanup failures propagate to stop listening.
 */
suspend fun WakeDetector.listenForCalls(
    source: suspend () -> ByteArray?,
    realtime: Boolean,
    wakeTimeoutMs: Long? = null,
    isSuppressed: () -> Boolean = { false },
    autoGainScale: () -> Double = { 1.0 },
    onWake: suspend (WakeWordInput) -> String,
): String {
    require(wakeTimeoutMs == null || wakeTimeoutMs > 0)
    while (true) {
        currentCoroutineContext().ensureActive()
        reset()
        val reason = coroutineScope {
            val input = WakeWordInput(PreRollFrameBuffer())
            val wake = CompletableDeferred<Boolean>()
            val reader = launch {
                input.capture(this@listenForCalls, source, realtime, wake, isSuppressed, autoGainScale)
            }
            try {
                val found = if (wakeTimeoutMs == null) wake.await() else withTimeout(wakeTimeoutMs) { wake.await() }
                if (!found) return@coroutineScope null
                onWake(input)
            } finally {
                reader.cancel()
            }
        } ?: return "no_wake_word"
        if (!realtime) return reason
    }
}
