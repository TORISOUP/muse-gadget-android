package jp.nuits.muse.wakeword

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

enum class WakeSensitivity(val nativeCode: Int) {
    LOW(0),
    DEFAULT(1),
    HIGH(2),
}

object MuseWakeWordNative {
    init {
        System.loadLibrary("muse_wakeword")
    }

    @JvmStatic
    external fun nativeCreate(sensitivity: Int, modelPath: ByteArray?): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeResetWindow(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeSetSuppressed(handle: Long, suppressed: Boolean): Boolean

    @JvmStatic
    external fun nativeIsSuppressed(handle: Long): Boolean

    @JvmStatic
    external fun nativeSetThreshold(handle: Long, threshold: Float): Boolean

    @JvmStatic
    external fun nativeGetThreshold(handle: Long): Float

    @JvmStatic
    external fun nativeTakePeakWindowMean(handle: Long): Float

    @JvmStatic
    external fun nativeFeed16k(handle: Long, pcm16k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeFeed24k(handle: Long, pcm24k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeFeed48k(handle: Long, pcm48k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeTakePeakScore(handle: Long): Float
}

interface WakeDetector {
    fun reset()

    val isSuppressed: Boolean
        get() = false

    fun setSuppressed(suppressed: Boolean) {}

    fun feed16k(pcm16k: ShortArray, frames: Int = pcm16k.size): Boolean =
        throw UnsupportedOperationException("16 kHz input is not supported by this detector")

    fun feed24k(pcm24k: ShortArray, frames: Int = pcm24k.size): Boolean

    fun feed48k(pcm48k: ShortArray, frames: Int = pcm48k.size): Boolean =
        throw UnsupportedOperationException("48 kHz input is not supported by this detector")

    fun feedPcm(pcmLe: ByteArray, sampleRateHz: Int = 24000): Boolean {
        require(pcmLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        require(sampleRateHz == 16000 || sampleRateHz == 24000 || sampleRateHz == 48000) {
            "Unsupported wake-word sample rate: $sampleRateHz Hz (expected 16000, 24000, or 48000)"
        }
        val samples = ShortArray(pcmLe.size / 2)
        ByteBuffer.wrap(pcmLe).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return when (sampleRateHz) {
            16000 -> feed16k(samples)
            24000 -> feed24k(samples)
            else -> feed48k(samples)
        }
    }
}

class WakeWordDetector(
    sensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    model: File? = null,
) : WakeDetector, Closeable {
    private val lock = Any()
    private val pcmScratch = ShortArray(2400)
    private var handle: Long = MuseWakeWordNative.nativeCreate(sensitivity.nativeCode, model?.absolutePath?.encodeToByteArray())

    init {
        if (handle == 0L) {
            throw IllegalStateException(if (model == null) "Hey Muse runner unavailable" else "Cannot open or run the requested Hey Muse model")
        }
    }

    /** Current five-inference window mean cutoff in (0, 1). */
    val threshold: Float
        get() = synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            MuseWakeWordNative.nativeGetThreshold(handle)
        }

    /** True while self-playback suppression is active (`ww_runner_set_suppressed`). */
    override val isSuppressed: Boolean
        get() = synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            MuseWakeWordNative.nativeIsSuppressed(handle)
        }

    /**
     * Suppresses wake-word detection during the gadget's own speaker playback (such as `sound.play`
     * or chimes), clearing streaming state on entry and resetting cleanly on exit while preserving
     * [threshold], matching the official firmware's `muse_wakeword_set_playback` contract.
     */
    override fun setSuppressed(suppressed: Boolean) {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeSetSuppressed(handle, suppressed)) {
                throw IllegalStateException("Hey Muse native suppression update failed")
            }
        }
    }

    override fun feed16k(pcm16k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm16k, frames, MuseWakeWordNative::nativeFeed16k)

    override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm24k, frames, MuseWakeWordNative::nativeFeed24k)

    override fun feed48k(pcm48k: ShortArray, frames: Int): Boolean =
        feedShorts(pcm48k, frames, MuseWakeWordNative::nativeFeed48k)

    override fun feedPcm(pcmLe: ByteArray, sampleRateHz: Int): Boolean {
        require(pcmLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val nativeFeed: (Long, ShortArray, Int) -> Int = when (sampleRateHz) {
            16000 -> MuseWakeWordNative::nativeFeed16k
            24000 -> MuseWakeWordNative::nativeFeed24k
            48000 -> MuseWakeWordNative::nativeFeed48k
            else -> throw IllegalArgumentException(
                "Unsupported wake-word sample rate: $sampleRateHz Hz (expected 16000, 24000, or 48000)"
            )
        }
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            val totalSamples = pcmLe.size / 2
            if (totalSamples == 0) {
                val rc = nativeFeed(handle, pcmScratch, 0)
                if (rc < 0) throw IllegalStateException("Hey Muse native inference failed; reset required")
                return rc == 1
            }
            var fired = false
            var sampleOffset = 0
            while (sampleOffset < totalSamples) {
                val chunk = minOf(pcmScratch.size, totalSamples - sampleOffset)
                var byteIdx = sampleOffset * 2
                for (i in 0 until chunk) {
                    val lo = pcmLe[byteIdx].toInt() and 0xff
                    val hi = pcmLe[byteIdx + 1].toInt() shl 8
                    pcmScratch[i] = (lo or hi).toShort()
                    byteIdx += 2
                }
                val rc = nativeFeed(handle, pcmScratch, chunk)
                if (rc < 0) {
                    throw IllegalStateException("Hey Muse native inference failed; reset required")
                }
                if (rc == 1) fired = true
                sampleOffset += chunk
            }
            return fired
        }
    }

    private inline fun feedShorts(
        pcm: ShortArray,
        frames: Int,
        nativeFeed: (Long, ShortArray, Int) -> Int,
    ): Boolean {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            require(frames in 0..pcm.size) { "Invalid PCM sample count" }
            val rc = nativeFeed(handle, pcm, frames)
            if (rc < 0) {
                throw IllegalStateException("Hey Muse native inference failed; reset required")
            }
            return rc == 1
        }
    }

    fun takePeakScore(): Float {
        synchronized(lock) {
            if (handle == 0L) return 0f
            return MuseWakeWordNative.nativeTakePeakScore(handle)
        }
    }

    /** Highest eligible five-inference mean since the last read or reset. */
    fun takePeakWindowMean(): Float = synchronized(lock) {
        check(handle != 0L) { "WakeWordDetector is closed" }
        MuseWakeWordNative.nativeTakePeakWindowMean(handle)
    }

    override fun reset() = resetRunner(0f)

    /** Clear the stream and select a custom cutoff. Plain reset() keeps this cutoff. */
    fun resetWithThreshold(threshold: Float) {
        require(threshold > 0f && threshold < 1f)
        resetRunner(threshold)
    }

    /**
     * Update the detection cutoff without clearing the microfrontend noise floor estimate or
     * streaming model state. Plain reset() keeps this cutoff.
     */
    fun setThreshold(threshold: Float) {
        require(threshold > 0f && threshold < 1f)
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeSetThreshold(handle, threshold)) {
                throw IllegalStateException("Hey Muse native threshold update failed")
            }
        }
    }

    /**
     * Clears the five-inference probability window, post-wake refractory hold, and peak registers
     * while preserving the microfrontend room noise floor estimate and streaming model state.
     * Pass [threshold] in `(0, 1)` to update the cutoff at the same time, or `0f` to keep [threshold].
     */
    fun resetWindow(threshold: Float = 0f) {
        require(threshold == 0f || (threshold > 0f && threshold < 1f))
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeResetWindow(handle, threshold)) {
                throw IllegalStateException("Hey Muse native window reset failed")
            }
        }
    }

    private fun resetRunner(threshold: Float) {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeReset(handle, threshold)) {
                throw IllegalStateException("Hey Muse native runner reset failed")
            }
        }
    }

    /** Tests chunk boundaries and reset across 16/24/48 kHz on generated tones and silence. Does not open a microphone. */
    fun selfCheck() {
        fun testWave(rate: Int) = ShortArray(4 * rate) { i ->
            val t = i.toDouble() / rate
            if ((t * 2).toInt() % 2 == 0) 0 else
                (6000 * kotlin.math.sin(2 * Math.PI * (300 + 200 * t) * t)).toInt().toShort()
        }
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            val savedCutoff = MuseWakeWordNative.nativeGetThreshold(handle)
            try {
                for (rate in intArrayOf(16000, 24000, 48000)) {
                    val audio = testWave(rate)
                    val frameStep = rate * 40 / 1000
                    for (step in intArrayOf(frameStep, 1, 3, 1023, rate)) {
                        resetRunner(0.22f)
                        for (start in audio.indices step step) {
                            val end = minOf(start + step, audio.size)
                            val frame = audio.copyOfRange(start, end)
                            val woke = when (rate) {
                                16000 -> feed16k(frame)
                                24000 -> feed24k(frame)
                                else -> feed48k(frame)
                            }
                            check(!woke) { "Wake signal detected on self-test tones ($rate Hz)" }
                        }
                    }
                    val bytes = ByteArray(audio.size * 2)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(audio)
                    resetRunner(0.22f)
                    check(!feedPcm(bytes, sampleRateHz = rate)) { "Wake signal detected on PCM byte self-test ($rate Hz)" }
                    setSuppressed(true)
                    check(isSuppressed) { "Expected detector suppression to engage" }
                    check(!feedPcm(bytes, sampleRateHz = rate)) { "Suppressed detector must not trigger ($rate Hz)" }
                    setSuppressed(false)
                    check(!isSuppressed) { "Expected detector suppression to clear" }
                    resetWindow(0.22f)
                }
            } finally {
                resetRunner(if (savedCutoff > 0f && savedCutoff < 1f) savedCutoff else 0f)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                val h = handle
                handle = 0L
                MuseWakeWordNative.nativeDestroy(h)
            }
        }
    }
}

class WakeWordBacklogException : java.io.IOException("Wake word capture exceeded the admission buffer")

/** One buffered 24 kHz PCM frame paired with the automatic preamp scale applied at capture time. */
class BufferedPcmFrame(
    val pcm: ByteArray,
    val autoGainScale: Double = 1.0,
)

/** One second before detection. At most 91 seconds including admission, measured in PCM bytes. */
class PreRollFrameBuffer(
    private val maxPreRollBytes: Int = 48_000,
    private val maxStartupBytes: Int = 91 * 48_000,
) {
    init {
        require(maxPreRollBytes in 0..maxStartupBytes && maxPreRollBytes % 2 == 0 && maxStartupBytes > 0)
    }

    private val frames = ArrayDeque<BufferedPcmFrame>()
    private var capturing = false
    private var bytes = 0
    private var muteUntilElapsedMs = 0L
    private var overflow = false
    var preRollBytesAtTrigger: Int = 0
        private set

    private fun normalizeScale(scale: Double): Double =
        if (scale.isFinite() && scale > 1.0) scale else 1.0

    @Synchronized
    fun pushFrame(
        frameBytes: ByteArray,
        nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime(),
        autoGainScale: Double = 1.0,
    ) {
        if (!offer(frameBytes, nowElapsedMs, autoGainScale)) {
            overflow = true
            throw WakeWordBacklogException()
        }
    }

    @Synchronized
    internal fun offer(frame: ByteArray, now: Long, autoGainScale: Double = 1.0): Boolean {
        require(frame.size in 2..1920 && frame.size % 2 == 0) { "Expected 1–960 PCM16 samples" }
        if (overflow) throw WakeWordBacklogException()
        if (capturing) {
            if (now < muteUntilElapsedMs) return true
            if (frame.size > maxStartupBytes - bytes) return false
        }
        frames.addLast(BufferedPcmFrame(frame, normalizeScale(autoGainScale)))
        bytes += frame.size
        while (!capturing && bytes > maxPreRollBytes) {
            val excess = bytes - maxPreRollBytes
            val first = frames.removeFirst()
            if (excess < first.pcm.size) {
                frames.addFirst(BufferedPcmFrame(first.pcm.copyOfRange(excess, first.pcm.size), first.autoGainScale))
            }
            bytes -= minOf(excess, first.pcm.size)
        }
        return true
    }

    /** Chime suppression and omission of the wake phrase are explicit application choices. */
    @Synchronized
    fun startCapture(includePreRoll: Boolean = true, muteUntilElapsedMs: Long = 0L) {
        check(!capturing) { "Capture already started" }
        if (!includePreRoll) {
            frames.clear()
            bytes = 0
        }
        preRollBytesAtTrigger = bytes
        this.muteUntilElapsedMs = muteUntilElapsedMs
        capturing = true
    }

    @Synchronized
    fun muteUntil(untilElapsedMs: Long) {
        muteUntilElapsedMs = maxOf(muteUntilElapsedMs, untilElapsedMs)
    }

    @Synchronized
    fun pollTriggeredBufferedFrame(): BufferedPcmFrame? {
        if (overflow) throw WakeWordBacklogException()
        if (!capturing) return null
        return frames.pollFirst()?.also { bytes -= it.pcm.size }
    }

    @Synchronized
    fun pollTriggeredFrame(): ByteArray? = pollTriggeredBufferedFrame()?.pcm

    @Synchronized
    fun backlogBytes(): Int = if (capturing) bytes else 0

    @Synchronized
    fun reset() {
        capturing = false
        muteUntilElapsedMs = 0L
        preRollBytesAtTrigger = 0
        frames.clear()
        bytes = 0
        overflow = false
    }
}
