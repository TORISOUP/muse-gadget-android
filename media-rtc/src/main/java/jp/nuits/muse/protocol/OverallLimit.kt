package jp.nuits.muse.protocol

/**
 * Recommended fail-safe grace ceiling (in seconds) past [RealtimeVoiceCall] / `RealtimeVideoCall`
 * `overallTimeoutSec` while Muse's reply is still finishing.
 */
const val DEFAULT_OVERALL_GRACE_SEC = 120.0

/**
 * Post-playback quiet window (in ms) required past `overallTimeoutSec` before treating a
 * multi-sentence Muse reply as finished, absorbing inter-sentence pauses and TTS chunk gaps.
 */
internal const val OVERALL_REPLY_SETTLE_MS = 3_000L

internal fun graceTimeoutMs(seconds: Double): Long {
    require(seconds.isFinite() && seconds >= 0.0) { "Grace timeout must be finite and non-negative" }
    return if (seconds == 0.0) 0L else (seconds * 1000).toLong().coerceAtLeast(1L)
}

/**
 * Whether a call that has run [elapsedMs] should end at its overall limit [overallMs].
 * When [graceMs] is 0 (the default), the call ends at [overallMs] as in the official reference client.
 * When [graceMs] > 0, new microphone input stops at [overallMs] and the call waits only while [busy]
 * (Muse speaking or finishing its reply), up to [graceMs].
 */
fun overallDue(elapsedMs: Long, overallMs: Long, busy: Boolean, graceMs: Long = 0L): Boolean =
    elapsedMs >= overallMs && (!busy || graceMs <= 0L || elapsedMs - overallMs >= graceMs)

internal fun isVoiceReplyBusy(turns: VoiceTurns, playback: VoicePlayback): Boolean =
    turns.working || playback.held || playback.replying
