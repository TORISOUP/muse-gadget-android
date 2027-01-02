package jp.nuits.muse.protocol

import kotlin.math.roundToInt

class MicStats {
    var sentSamples = 0L
        internal set
    var mutedSamples = 0L
        internal set
    var belowThresholdFrames = 0L
        internal set
    var gatedSamples = 0L
        internal set
    val sentSeconds get() = sentSamples / 24000.0
    val mutedSeconds get() = mutedSamples / 24000.0
    val gatedSeconds get() = gatedSamples / 24000.0
    val mutedFraction get() = if (sentSamples == 0L) 0.0 else mutedSamples.toDouble() / sentSamples
}

/** Count only frames accepted by the transport. The input position also includes discarded capture. */
internal class MicInput(
    private val threshold: Int,
    collectStats: Boolean,
    speechTimeoutSec: Double? = null,
    private var speechAfterBytes: Long = 0,
    private val trackIdleActivity: Boolean = true,
) {
    init {
        require(threshold in 0..32767) { "Mic threshold must be between 0 and 32767" }
        require(speechAfterBytes >= 0)
        speechTimeoutSec?.let { timeoutMs(it) }
    }

    private companion object {
        const val WAKE_SPEECH_RMS = 300
    }

    val stats = if (collectStats) MicStats() else null
    private var lastSpeech: Long? = null
    private var quietBytes = speechTimeoutSec?.times(48000)
    // Clearing the wake guard is final, so noise alone must never count here.
    private val quietSpeech = SpeechActivity(loudNoiseCounts = false)
    @Volatile var noSpeech = false
        private set

    fun armWake(preRollBytes: Int) {
        require(preRollBytes in 0..48_000)
        if (quietBytes == null) {
            quietBytes = 5.0 * 48000
            speechAfterBytes = preRollBytes.toLong()
        }
    }

    class Frame internal constructor(
        val pcm: ByteArray,
        val rms: Int,
        val active: Boolean,
        val muted: Boolean,
        val capturedMs: Long,
        private val rawPcm: ByteArray,
        private val normalizedScale: Double,
        private val sampleRateHz: Int,
        private var cachedUnboosted24k: DoubleArray?,
        val quietSpeech: SpeechActivity.State?,
        val quietVoice: Boolean,
    ) {
        val unboosted24k: DoubleArray
            get() = cachedUnboosted24k ?: SpeechActivity.unboosted24k(rawPcm, normalizedScale, sampleRateHz).also {
                cachedUnboosted24k = it
            }
    }

    fun prepare(
        pcm: ByteArray,
        eof: Boolean,
        now: Long,
        autoGainScale: Double = 1.0,
        sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
    ): Frame {
        val scale = SpeechActivity.normalizeScale(autoGainScale)
        val wakeThreshold = (WAKE_SPEECH_RMS * scale).roundToInt()
        val needsQuiet = !eof && (quietBytes != null || scale > 1.0 && (threshold > 0 || trackIdleActivity))
        val rms: Int
        val unboosted: DoubleArray?
        if (needsQuiet) {
            val pair = SpeechActivity.rmsAndUnboosted24k(pcm, scale, sampleRateHz)
            rms = pair.first
            unboosted = pair.second
        } else {
            rms = RealtimeVoiceCall.pcmRms(pcm)
            unboosted = null
        }
        val quiet = if (unboosted != null) quietSpeech.preview(unboosted) else null
        // Without automatic gain, keep the official 300 RMS rule alone.
        val quietVoice = scale > 1.0 && quiet?.speech == true
        val active = rms >= maxOf(wakeThreshold, threshold) || quietVoice && rms >= threshold
        val muted = eof || rms < threshold && lastSpeech?.let { now - it <= 400 } != true
        return Frame(
            pcm = if (muted && !eof) ByteArray(pcm.size) else pcm,
            rms = rms,
            active = active,
            muted = muted,
            capturedMs = now,
            rawPcm = pcm,
            normalizedScale = scale,
            sampleRateHz = sampleRateHz,
            cachedUnboosted24k = unboosted,
            quietSpeech = quiet,
            quietVoice = quietVoice,
        )
    }

    fun gated(pcm: ByteArray, eof: Boolean = false) {
        quietSpeech.reset()
        if (!eof && stats != null) {
            stats.gatedSamples += pcm.size / 2
        }
    }

    fun sent(frame: Frame, eof: Boolean = false, position: Long = 0) {
        // A hold can discard prepared audio before the transport accepts it.
        if (frame.active) lastSpeech = frame.capturedMs
        // The wake phrase before this boundary must not lend its last frames to the 80 ms.
        val counted = position >= speechAfterBytes
        val quiet = frame.quietSpeech.takeIf { !eof && !frame.muted && counted }
        if (quiet != null) quietSpeech.commit(quiet) else quietSpeech.reset()
        if (!eof && stats != null) {
            val samples = frame.pcm.size / 2
            stats.sentSamples += samples
            if (frame.rms < threshold) stats.belowThresholdFrames++
            if (frame.muted) stats.mutedSamples += samples
        }
        val left = quietBytes ?: return
        if (eof || counted) {
            val speechHeard = quiet != null && (frame.quietVoice || quiet.loud)
            quietBytes = if (speechHeard) null else left - frame.pcm.size
            noSpeech = quietBytes?.let { it <= 0 } == true
        }
    }
}
