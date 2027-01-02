package jp.nuits.muse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import jp.nuits.muse.protocol.CheckStatus
import jp.nuits.muse.protocol.DeviceCheck
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.rtc.MuseOpusDecoder
import jp.nuits.muse.rtc.MuseOpusEncoder
import jp.nuits.muse.rtc.Pcm16To24
import jp.nuits.muse.rtc.Pcm24To48Upsampler
import jp.nuits.muse.rtc.Pcm48To24Downsampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** Query formats and exercise Opus on synthetic silence. Does not open a microphone or speaker. */
fun checkAudio(deviceRate: Int = 24000): List<DeviceCheck> {
    require(deviceRate == 24000 || deviceRate == 48000)
    fun check(name: String, test: () -> Boolean) = if (runCatching(test).getOrDefault(false)) {
        DeviceCheck(name, CheckStatus.OK, "Supported")
    } else DeviceCheck(name, CheckStatus.FAIL, "Unavailable")
    return listOf(
        check("PCM input $deviceRate Hz") {
            AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("PCM output $deviceRate Hz") {
            AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("Opus") {
            val packet = MuseOpusEncoder().use { it.encode(ByteArray(MuseOpusEncoder.FRAME_BYTES)) }
            MuseOpusDecoder().use { it.decode(packet).size == MuseOpusEncoder.FRAME_BYTES }
        },
    )
}

private const val FRAME = RealtimeVoiceCall.FRAME_BYTES
private const val QUEUE = FRAME * 8

/**
 * Device latency read from audio timestamps, as the official clients take the value the audio device
 * reports. Reads at most every [everyMs]; keeps the last good value while the device has none.
 */
internal class LatencyMeter(private val fallbackMs: Long, private val everyMs: Long = 500L) {
    private var lastReadNanos = Long.MIN_VALUE
    @Volatile private var measured: Long? = null

    /** [read] returns the latency in ms, or null when the device gives no timestamp yet. */
    fun value(read: () -> Long?): Long {
        val now = System.nanoTime()
        if (lastReadNanos == Long.MIN_VALUE || now - lastReadNanos >= everyMs * 1_000_000) {
            lastReadNanos = now
            runCatching(read).getOrNull()?.let {
                measured = it.coerceIn(0L, RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
            }
        }
        return measured ?: fallbackMs
    }

    companion object {
        /** Frames from [laterFrame] back to [frame], in ms at [rate]. */
        fun framesMs(laterFrame: Long, frame: Long, rate: Int) = (laterFrame - frame) * 1000 / rate
    }
}

/**
 * Counts are always in 24 kHz PCM bytes, including when using a 48 kHz device.
 *
 * @param outputLatencyMs a known delay from the playback head to the speaker. Null (the default)
 *   measures it from AudioTrack timestamps, and uses 0 until the device reports one.
 * @param usage the [AudioAttributes] usage Muse's voice plays as, which picks its volume stream.
 *   The default, [AudioAttributes.USAGE_ASSISTANT], shares the music volume on Android 11 and older;
 *   an app that turns the music down during a call can pass another (for example
 *   [AudioAttributes.USAGE_VOICE_COMMUNICATION]) so the voice stays as loud.
 */
class AndroidPcm24kTrack(
    private val deviceRate: Int = 24000,
    queueFrames: Int = 8,
    outputLatencyMs: Long? = null,
    private val usage: Int = AudioAttributes.USAGE_ASSISTANT,
) : VoicePcmSink, java.io.Closeable {
    private val fixedOutputLatencyMs: Long? = outputLatencyMs

    init {
        require(deviceRate == 24000 || deviceRate == 48000)
        require(queueFrames in 8..125)
        require(fixedOutputLatencyMs == null || fixedOutputLatencyMs in 0L..RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
    }

    private val latency = LatencyMeter(fallbackMs = 0L)
    private val stamp = AudioTimestamp()

    /** Audio past the playback head that has not reached the speaker yet. */
    override val outputLatencyMs: Long
        get() = fixedOutputLatencyMs ?: latency.value { measureOutputLatency() }

    @Synchronized
    private fun measureOutputLatency(): Long? {
        if (released || track.playState != AudioTrack.PLAYSTATE_PLAYING) return null
        if (!track.getTimestamp(stamp)) return null
        val heard = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * deviceRate / 1_000_000_000
        val head = (track.playbackHeadPosition.toLong() and 0xffffffffL) + headWrap
        return LatencyMeter.framesMs(head, heard, deviceRate).takeIf { it >= 0 }
    }

    private val ratio = deviceRate / 24000
    private var upsampler = Pcm24To48Upsampler()
    private var released = false
    private val requestedCapacity = FRAME * queueFrames
    private val minBuf = AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(deviceRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(minBuf, requestedCapacity * ratio))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
        .apply {
            try { play() } catch (e: Exception) { release(); throw e }
        }

    /**
     * What the track really holds, at 24 kHz. A device may make the buffer smaller than asked
     * (seen with USAGE_VOICE_COMMUNICATION), and counting on the asked size overfilled it.
     */
    override val queueCapacityBytes = minOf(requestedCapacity, track.bufferSizeInFrames * 2 / ratio).coerceAtLeast(FRAME)

    /** Audio dropped because the track stayed full past [WRITE_WAIT_MS]; the call goes on. */
    @Volatile var droppedBytes = 0L
        private set
    private var written = 0L
    private var lastHead = 0L
    private var headWrap = 0L
    private var writes = 0
    private var emptyBeforeWrite = 0
    private var maxWriteNs = 0L
    private var discardedBytes = 0L
    private var firstQueue = 0
    private var lowQueue = Int.MAX_VALUE

    override val queuedBytes: Int
        @Synchronized get() {
            if (released || track.playState != AudioTrack.PLAYSTATE_PLAYING) throw IOException("Audio output stopped")
            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (head < lastHead) headWrap += 0x100000000L
            lastHead = head
            return ((written - headWrap - head).coerceAtLeast(0) * 2 / ratio).coerceAtMost(queueCapacityBytes.toLong()).toInt()
        }

    @Synchronized
    override fun writePcm(pcm: ByteArray): Int {
        require(pcm.size in 2..FRAME && pcm.size % 2 == 0)
        val queued = queuedBytes
        if (writes > 0) {
            lowQueue = minOf(lowQueue, queued)
            if (queued == 0) emptyBeforeWrite++
        }
        val start = System.nanoTime()
        if (queued + pcm.size > queueCapacityBytes) throw IOException("Audio playback queue full")
        val bytes = if (ratio == 2) upsampler.feed(pcm) else pcm
        val count = writeAll(bytes.size, { off, len -> track.write(bytes, off, len, AudioTrack.WRITE_NON_BLOCKING) })
        written += count / 2
        if (count < bytes.size) droppedBytes += (bytes.size - count) / ratio
        maxWriteNs = maxOf(maxWriteNs, System.nanoTime() - start)
        val pending = queuedBytes
        if (writes++ == 0) firstQueue = pending
        return pending
    }

    @Synchronized
    override fun flushPcm(): Int {
        if (released) return 0
        val discarded = queuedBytes
        discardedBytes += discarded
        track.pause()
        track.flush()
        written = 0
        lastHead = 0
        headWrap = 0
        upsampler = Pcm24To48Upsampler()
        track.play()
        return discarded
    }

    @Synchronized
    override fun close() {
        if (released) return
        released = true
        try {
            track.pause()
            track.flush()
            track.stop()
            if (writes > 0) android.util.Log.d("MusePlayback",
                "writes=$writes underruns=${track.underrunCount} emptyBeforeWrite=$emptyBeforeWrite " +
                    "firstBytes=$firstQueue minBytes=${if (writes > 1) lowQueue else 0} " +
                    "maxWriteUs=${maxWriteNs / 1000} discardedBytes=$discardedBytes")
        } finally {
            track.release()
        }
    }
}

private const val WRITE_WAIT_MS = 40L

/**
 * Writes [size] bytes through [write] (offset, length; returns bytes taken or a negative error),
 * retrying while the track is full for up to [waitMs]. Returns the bytes taken; what is left is
 * dropped by the caller, so a briefly full track skips a few milliseconds instead of ending the
 * call. A negative result (a dead or invalid track) still fails.
 */
internal fun writeAll(
    size: Int,
    write: (Int, Int) -> Int,
    waitMs: Long = WRITE_WAIT_MS,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    sleep: (Long) -> Unit = { Thread.sleep(it) },
): Int {
    var done = 0
    val until = now() + waitMs
    while (done < size) {
        val count = write(done, size - done)
        if (count < 0) throw IOException("AudioTrack write failed ($count)")
        done += count
        if (done < size) {
            if (now() >= until) break
            sleep(5L)
        }
    }
    return done
}

/**
 * One 40 ms microphone capture frame: [pcm24k] resampled for 24 kHz voice/video calls, and
 * [nativePcm] at [nativeSampleRate] (16, 24, or 48 kHz, after high-pass filtering and gain) so a
 * wake-word detector can consume the microphone's own rate without a second resampler pass.
 *
 * [captureEndElapsedMs] is when the last sample was recorded, on the `SystemClock.elapsedRealtime`
 * clock. It is fixed at the read, so later delays do not make old audio look new. Null when the
 * device reports no timestamp and the frame was already waiting in the recording buffer.
 *
 * [earliestStartElapsedMs] is never null once captured: no sample is older than this. While the end
 * is unknown it continues from the previous frame, so a reader catching up with the buffer can keep
 * excluding what may have been recorded during a sound. It is the start time once the end is known.
 */
class CapturedPcmFrame(
    val pcm24k: ByteArray,
    val nativePcm: ByteArray,
    val nativeSampleRate: Int,
    val autoGainScale: Double = 1.0,
    val captureEndElapsedMs: Long? = null,
    val earliestStartElapsedMs: Long? = captureEndElapsedMs?.let {
        val bytes = if (pcm24k.isNotEmpty()) pcm24k.size else nativePcm.size
        val rate = if (pcm24k.isNotEmpty()) RealtimeVoiceCall.SAMPLE_RATE else nativeSampleRate
        it - bytes.toLong() * 1000 / (rate * 2)
    },
)

/** Follows a recording from [startedMs]: frames are contiguous, so each starts no earlier than the last one ended. */
internal class CaptureClock(startedMs: Long) {
    private var earliestNextMs = startedMs

    /** [endMs] is the known end of the next frame, or null. Returns the earliest time it can have started. */
    fun earliestStart(endMs: Long?, durationMs: Long): Long {
        val start = endMs?.minus(durationMs) ?: earliestNextMs
        earliestNextMs = start + durationMs
        return start
    }
}

// A read that waited at least this long emptied the buffer, so its frame ended as it returned.
private const val LIVE_READ_MS = 15L

/**
 * [timestampMs] is the capture end from audio timestamps. One that trails the read by more than
 * [RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS] is a device error, not audio held in the buffer.
 */
internal fun captureEndMs(timestampMs: Long?, fixedLatencyMs: Long?, readEndMs: Long, blockedMs: Long): Long? = when {
    fixedLatencyMs != null -> readEndMs - fixedLatencyMs
    timestampMs != null && readEndMs - timestampMs <= RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS ->
        minOf(timestampMs, readEndMs)
    blockedMs >= LIVE_READ_MS -> readEndMs
    else -> null
}

/**
 * Start capture on the first read, so VM lookup and admission cannot queue pre-call audio or
 * activate the microphone before reading begins.
 *
 * @param deviceRate the rate the microphone is opened at (`16000`, `24000`, or `48000`), or `null`
 *   (the default) to detect the microphone's native rate automatically on the first read via
 *   [nativeInputRate] and [captureRateFor] so Android's capture path does not apply
 *   linear-interpolation resampling.
 * @param inputLatencyMs a known delay from the microphone to [nextFrame]. Null (the default)
 *   measures it from AudioRecord timestamps, and uses 0 until the device reports one.
 * @param audioSource the [MediaRecorder.AudioSource] passed to [AudioRecord] (defaults to
 *   [MediaRecorder.AudioSource.VOICE_RECOGNITION]).
 * @param gainDb manual software microphone gain in dB
 *   ([MicPcmConditioner.MIN_GAIN_DB]..[MicPcmConditioner.MAX_GAIN_DB]), applied before resampling.
 * @param highPassHz first-order high-pass cutoff in Hz (defaults to [MicPcmConditioner.DEFAULT_HIGH_PASS_HZ],
 *   or `0.0` to disable) to remove DC offset and low-frequency rumble before gain.
 * @param autoGain enables noise-floor-guarded slow automatic preamp boost (defaults to `true`, up to
 *   [MicPcmConditioner.DEFAULT_MAX_AUTO_GAIN_DB]) so quiet far-field microphones reach the wake-word
 *   front end's operating range without lifting background noise above the speech-activity gate.
 */
class AndroidMic24kCapture(
    deviceRate: Int? = null,
    inputLatencyMs: Long? = null,
    val audioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION,
    gainDb: Double = 0.0,
    val highPassHz: Double = MicPcmConditioner.DEFAULT_HIGH_PASS_HZ,
    val autoGain: Boolean = true,
) : VoicePcmSource, java.io.Closeable {
    private val requestedDeviceRate: Int? = deviceRate
    private val fixedInputLatencyMs: Long? = inputLatencyMs

    @Volatile
    private var resolvedDeviceRate: Int? = deviceRate

    /**
     * Active capture sample rate (`16000`, `24000`, or `48000`), or `null` before the first read
     * when [deviceRate] was omitted for lazy native-rate detection.
     */
    val deviceRate: Int?
        get() = resolvedDeviceRate

    @Volatile
    private var configuredGainDb: Double = gainDb

    internal var probeNativeRate: () -> Int? = { nativeInputRate(audioSource) }

    init {
        require(deviceRate == null || deviceRate == 16000 || deviceRate == 24000 || deviceRate == 48000)
        require(fixedInputLatencyMs == null || fixedInputLatencyMs in 0L..RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
        MicPcmConditioner.validateHighPassHz(highPassHz)
        MicPcmConditioner.validateGainDb(gainDb)
    }

    private class CaptureSession(
        val rate: Int,
        val record: AudioRecord,
        val conditioner: MicPcmConditioner,
        val readBytes: Int,
        val decimator: Pcm48To24Downsampler?,
        val upsampler: Pcm16To24?,
        val clock: CaptureClock,
        var resamplerActive: Boolean = false,
    )

    private val startMutex = Mutex()
    @Volatile
    private var activeSession: CaptureSession? = null
    private var closed = false

    /** Manual software microphone gain in dB, mutable before or while capture is running. */
    var gainDb: Double
        get() = activeSession?.conditioner?.gainDb ?: configuredGainDb
        set(value) {
            MicPcmConditioner.validateGainDb(value)
            synchronized(this) {
                configuredGainDb = value
                activeSession?.conditioner?.gainDb = value
            }
        }

    /** Total currently applied software gain in dB (manual [gainDb] plus live [autoGain] boost). */
    val appliedGainDb: Double
        get() = activeSession?.conditioner?.appliedGainDb ?: configuredGainDb

    @Volatile
    private var lastFrameAutoGainScale: Double = 1.0

    override val autoGainScale: Double
        get() = lastFrameAutoGainScale

    private val latency = LatencyMeter(fallbackMs = 0L)
    private val stamp = AudioTimestamp()
    @Volatile private var framesRead = 0L

    /** How long ago the newest frame read was captured. */
    override val inputLatencyMs: Long
        get() = fixedInputLatencyMs ?: latency.value { measureInputLatency() }

    private fun measureInputLatency(): Long? =
        timestampedCaptureEndMs()?.let { SystemClock.elapsedRealtime() - it }?.takeIf { it >= 0 }

    /** When the newest frame read was captured, or null while the device gives no timestamp. */
    private fun timestampedCaptureEndMs(): Long? = synchronized(this) {
        val session = activeSession
        if (closed || session == null) return null
        if (session.record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) != AudioRecord.SUCCESS) return null
        (stamp.nanoTime + (framesRead - stamp.framePosition) * 1_000_000_000 / session.rate) / 1_000_000
    }

    override val realtime = true

    @SuppressLint("MissingPermission")
    private suspend fun openOrGetSession(): CaptureSession {
        synchronized(this) {
            check(!closed)
            activeSession?.let { return it }
        }
        return startMutex.withLock {
            synchronized(this) {
                check(!closed)
                activeSession?.let { return@withLock it }
            }
            val rate = resolveDeviceRate(requestedDeviceRate, probeNativeRate)
            synchronized(this) { check(!closed) }
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = AudioRecord(
                audioSource, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, QUEUE * rate / 24000),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw IOException("AudioRecord initialization failed")
            }
            var handedOff = false
            try {
                val startedMs = SystemClock.elapsedRealtime()
                rec.startRecording()
                synchronized(this) {
                    check(!closed)
                    val conditioner = MicPcmConditioner(
                        sampleRateHz = rate,
                        highPassHz = highPassHz,
                        gainDb = configuredGainDb,
                        autoGain = autoGain,
                    )
                    val created = CaptureSession(
                        rate = rate,
                        record = rec,
                        conditioner = conditioner,
                        readBytes = FRAME * rate / 24000,
                        decimator = if (rate == 48000) Pcm48To24Downsampler() else null,
                        upsampler = if (rate == 16000) Pcm16To24() else null,
                        clock = CaptureClock(startedMs),
                    )
                    resolvedDeviceRate = rate
                    activeSession = created
                    handedOff = true
                    created
                }
            } finally {
                if (!handedOff) {
                    runCatching {
                        if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
                    }
                    rec.release()
                }
            }
        }
    }

    /**
     * Reads the next 40 ms frame, returning both the conditioned native-rate PCM (for direct
     * 16/24/48 kHz wake-word detection) and the 24 kHz PCM for calls.
     *
     * When [produce24k] is `false`, 24 kHz generation is skipped across all capture rates and
     * [CapturedPcmFrame.pcm24k] is empty so standby monitoring never runs unused resampling.
     * Switching back to `produce24k = true` resets resampler state cleanly before resuming.
     */
    suspend fun nextCapturedFrame(produce24k: Boolean = true): CapturedPcmFrame = withContext(Dispatchers.IO) {
        val session = openOrGetSession()
        if (session.record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone stopped")
        val frame = ByteArray(session.readBytes)
        val readStart = SystemClock.elapsedRealtime()
        val count = session.record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
        val readEnd = SystemClock.elapsedRealtime()
        if (count <= 0 || count % 2 != 0) throw IOException("AudioRecord read failed ($count)")
        framesRead += count / 2
        val captureEnd = captureEndMs(timestampedCaptureEndMs(), fixedInputLatencyMs, readEnd, readEnd - readStart)
        val nativeBytes = if (count == frame.size) frame else frame.copyOf(count)
        session.conditioner.processInPlace(nativeBytes)
        val gainScale = session.conditioner.lastFrameAutoGainScale
        lastFrameAutoGainScale = gainScale
        val (pcm24k, active) = producePcm24k(
            nativeBytes = nativeBytes,
            produce24k = produce24k,
            decimator = session.decimator,
            upsampler = session.upsampler,
            wasActive = session.resamplerActive,
        )
        session.resamplerActive = active
        CapturedPcmFrame(
            pcm24k = pcm24k,
            nativePcm = nativeBytes,
            nativeSampleRate = session.rate,
            autoGainScale = gainScale,
            captureEndElapsedMs = captureEnd,
            earliestStartElapsedMs = session.clock.earliestStart(captureEnd, count * 500L / session.rate),
        )
    }

    override suspend fun nextFrame(): ByteArray = nextCapturedFrame(produce24k = true).pcm24k

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val session = activeSession
        activeSession = null
        if (session != null) {
            try { session.record.stop() } finally { session.record.release() }
        }
    }

    companion object {
        private val EMPTY_PCM = ByteArray(0)

        internal fun producePcm24k(
            nativeBytes: ByteArray,
            produce24k: Boolean,
            decimator: Pcm48To24Downsampler?,
            upsampler: Pcm16To24?,
            wasActive: Boolean,
        ): Pair<ByteArray, Boolean> {
            if (!produce24k) return EMPTY_PCM to false
            return when {
                decimator != null -> {
                    if (!wasActive) decimator.reset()
                    decimator.feed(nativeBytes) to true
                }
                upsampler != null -> {
                    if (!wasActive) upsampler.reset()
                    upsampler.feed(nativeBytes) to true
                }
                else -> nativeBytes to true
            }
        }
        /**
         * The rate the device's microphone runs at for [audioSource], read from Android's recording
         * configuration (API 29+) by opening it for a moment. Null when it cannot be told. Call it
         * while no capture of yours is open.
         */
        @SuppressLint("MissingPermission")
        fun nativeInputRate(audioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION): Int? {
            if (android.os.Build.VERSION.SDK_INT < 29) return null
            val probe = runCatching {
                AudioRecord(
                    audioSource, 24000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    AudioRecord.getMinBufferSize(24000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                )
            }.getOrNull() ?: return null
            return try {
                if (probe.state != AudioRecord.STATE_INITIALIZED) return null
                probe.startRecording()
                probe.read(ByteArray(FRAME), 0, FRAME, AudioRecord.READ_BLOCKING)
                probe.activeRecordingConfiguration?.format?.sampleRate?.takeIf { it > 0 }
            } catch (_: Exception) {
                null
            } finally {
                runCatching { probe.stop() }
                probe.release()
            }
        }

        /** The [AndroidMic24kCapture] deviceRate for a microphone running at [native]. */
        fun captureRateFor(native: Int?): Int = when (native) {
            16000 -> 16000
            48000 -> 48000
            else -> 24000
        }

        internal inline fun resolveDeviceRate(requested: Int?, probeNativeRate: () -> Int?): Int {
            if (requested != null) {
                require(requested == 16000 || requested == 24000 || requested == 48000)
                return requested
            }
            return captureRateFor(probeNativeRate())
        }
    }
}
