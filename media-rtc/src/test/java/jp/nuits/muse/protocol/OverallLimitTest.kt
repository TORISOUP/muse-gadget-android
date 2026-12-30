package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OverallLimitTest {
    private val graceMs = graceTimeoutMs(DEFAULT_OVERALL_GRACE_SEC)

    @Test fun beforeTheLimitNever() {
        assertFalse(overallDue(299_999, 300_000, busy = false, graceMs = graceMs))
        assertFalse(overallDue(299_999, 300_000, busy = true, graceMs = 0L))
    }

    @Test fun zeroGraceEndsAtTheLimitEvenWhenBusy() {
        assertTrue(overallDue(300_000, 300_000, busy = true))
        assertTrue(overallDue(300_000, 300_000, busy = false))
    }

    @Test fun atTheLimitWhenQuietEndsImmediately() {
        assertTrue(overallDue(300_000, 300_000, busy = false, graceMs = graceMs))
    }

    @Test fun waitsWhileMuseSpeaksUpToGraceCeiling() {
        assertFalse(overallDue(300_000, 300_000, busy = true, graceMs = graceMs))
        assertFalse(overallDue(300_000 + graceMs - 1, 300_000, busy = true, graceMs = graceMs))
        assertTrue(overallDue(300_000 + graceMs, 300_000, busy = true, graceMs = graceMs))
    }

    @Test fun graceTimeoutValidatesNonNegativeFiniteSeconds() {
        assertEquals(0L, graceTimeoutMs(0.0))
        assertEquals(120_000L, graceTimeoutMs(120.0))
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(-1.0) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.POSITIVE_INFINITY) }
    }

    @Test fun retiredToolTurnDoesNotHoldGraceOrSilenceBusyAfterPlaybackEnds() {
        val turns = VoiceTurns {}
        val sink = object : VoicePcmSink {
            override val queueCapacityBytes = 0
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int = 0
            override fun flushPcm(): Int = 0
        }
        val playback = VoicePlayback(sink, halfDuplex = true, emit = {})

        turns.turn(JSONObject().put("type", "hatch.voice.turn_started")
            .put("submission_message_id", "sub1").put("item_id", "item1"))
        assertTrue(isVoiceReplyBusy(turns, playback))

        val created = JSONObject().put("type", "response.created")
            .put("response", JSONObject().put("id", "r1"))
        turns.response("response.created", created.optJSONObject("response"))
        playback.event(created)
        assertTrue(isVoiceReplyBusy(turns, playback))

        val done = JSONObject().put("type", "response.done")
            .put("response", JSONObject().put("id", "r1"))
        turns.response("response.done", done.optJSONObject("response"))
        playback.event(done)
        turns.turn(JSONObject().put("type", "hatch.voice.turn_settled")
            .put("response_message_id", JSONObject.NULL).put("async_handoffs_pending", 0))

        // Unidentified settlement keeps turns.busy true for deduplication, while turns.working is false.
        assertTrue(turns.busy)
        assertFalse(turns.working)
        assertFalse(isVoiceReplyBusy(turns, playback))
        assertTrue(overallDue(305_000, 300_000, isVoiceReplyBusy(turns, playback), graceMs))
    }

    @Test fun bridgesInterSentencePausePastOverallLimitAndEndsAfterThreeSecondsOrFlush() {
        var now = 10_000L
        val turns = VoiceTurns {}
        val sink = object : VoicePcmSink {
            override val queueCapacityBytes = 0
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int = pcm.size
            override fun flushPcm(): Int = 0
        }
        val playback = VoicePlayback(sink, halfDuplex = true, emit = {}, clock = { now })

        val audibleFrame = ByteArray(RealtimeVoiceCall.FRAME_BYTES) { if (it % 2 == 0) 0 else 20 }
        val delta = JSONObject().put("type", "response.output_audio.delta")
        playback.audio(delta, audibleFrame, ready = true, latest = "r1")
        playback.play() // 40 ms audible frame -> speechEndMs = 10_040

        // 1.5 s inter-sentence gap (> 200 ms SETTLE_MS, < 3,000 ms OVERALL_REPLY_SETTLE_MS) stays protected.
        now = 10_040L + 1_500L
        assertFalse(isVoiceReplyBusy(turns, playback))
        assertTrue(playback.withinReplySettle())
        assertFalse(overallDue(301_500, 300_000, isVoiceReplyBusy(turns, playback) || playback.withinReplySettle(), graceMs))

        // Just before 3.0 s stays protected; at 3.0 s of silence the call ends cleanly.
        now = 10_040L + OVERALL_REPLY_SETTLE_MS - 1L
        assertTrue(playback.withinReplySettle())
        now = 10_040L + OVERALL_REPLY_SETTLE_MS
        assertFalse(playback.withinReplySettle())
        assertTrue(overallDue(303_000, 300_000, isVoiceReplyBusy(turns, playback) || playback.withinReplySettle(), graceMs))

        // Explicit flush / barge-in clears the settle window immediately.
        playback.audio(delta, audibleFrame, ready = true, latest = "r2")
        playback.play()
        now += 100L
        assertTrue(playback.withinReplySettle())
        playback.flush()
        assertFalse(playback.withinReplySettle())
    }
}
