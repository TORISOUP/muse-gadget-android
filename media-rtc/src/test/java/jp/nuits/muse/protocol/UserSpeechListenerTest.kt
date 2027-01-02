package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class UserSpeechListenerTest {
    private val transcription = "conversation.item.input_audio_transcription"
    private val heard = mutableListOf<String>()
    private val turns = VoiceTurns {}
    private val speech = UserSpeech(object : UserSpeechListener {
        override fun onSpeechSuppressed(itemId: String) { heard += "suppressed:$itemId" }
        override fun onSpeechStarted(itemId: String) { heard += "started:$itemId" }
        override fun onSpeechStopped(itemId: String) { heard += "stopped:$itemId" }
        override fun onTranscriptDelta(itemId: String, text: String) { heard += "delta:$itemId:$text" }
        override fun onTranscriptDone(itemId: String, text: String) { heard += "done:$itemId:$text" }
    }, turns)

    private fun feed(type: String, vararg fields: Pair<String, Any>) =
        speech.onServerEvent(JSONObject(mapOf("type" to type, *fields)))

    @Test fun reportsAnUtteranceInServerOrder() {
        feed("input_audio_buffer.speech_started", "item_id" to "a")
        feed("$transcription.delta", "item_id" to "a", "delta" to "hello")
        feed("$transcription.delta", "item_id" to "a", "delta" to " there")
        feed("input_audio_buffer.speech_stopped", "item_id" to "a")
        feed("$transcription.completed", "item_id" to "a", "transcript" to "hello there")
        assertEquals(
            listOf("started:a", "delta:a:hello", "delta:a: there", "stopped:a", "done:a:hello there"), heard,
        )
    }

    @Test fun preservesLateFinalsAndIgnoresReplayedBoundariesAndStaleText() {
        feed("input_audio_buffer.speech_started", "item_id" to "a")
        feed("input_audio_buffer.speech_started", "item_id" to "b")
        feed("input_audio_buffer.speech_started", "item_id" to "a")
        feed("input_audio_buffer.speech_stopped", "item_id" to "a")
        feed("input_audio_buffer.speech_stopped", "item_id" to "a")
        feed("$transcription.delta", "item_id" to "b", "delta" to "次")
        feed("$transcription.completed", "item_id" to "a", "transcript" to "前")
        feed("$transcription.delta", "item_id" to "a", "delta" to "old")
        feed("$transcription.failed", "item_id" to "a")
        feed("$transcription.completed", "item_id" to "b", "transcript" to "次")
        feed("input_audio_buffer.speech_stopped", "item_id" to "b")
        assertEquals(
            listOf("started:a", "started:b", "stopped:a", "delta:b:次", "done:a:前", "done:b:次", "stopped:b"), heard,
        )
    }

    @Test fun suppressionCanRetractAFinalCaptionOnlyOnce() {
        feed("$transcription.completed", "item_id" to "a", "transcript" to "final")
        repeat(2) {
            if (turns.suppress("a")) speech.suppressed("a")
        }
        feed("$transcription.delta", "item_id" to "a", "delta" to "stale")
        assertEquals(listOf("done:a:final", "suppressed:a"), heard)
    }

    @Test fun suppressionOnlyDiscardsTheMatchingCaption() {
        feed("$transcription.delta", "item_id" to "a", "delta" to "partial")
        feed("input_audio_buffer.speech_started", "item_id" to "b")
        if (turns.suppress("a")) speech.suppressed("a")
        feed("$transcription.delta", "item_id" to "a", "delta" to "more")
        feed("$transcription.completed", "item_id" to "a", "transcript" to "discard")
        feed("$transcription.completed", "item_id" to "b", "transcript" to "keep")
        assertEquals(listOf("delta:a:partial", "started:b", "suppressed:a", "done:b:keep"), heard)
    }

    @Test fun nothingRecognizedIsAnEmptyText() {
        feed("$transcription.failed", "item_id" to "a")
        feed("$transcription.completed", "item_id" to "b")
        assertEquals(listOf("done:a:", "done:b:"), heard)
    }

    @Test fun unstartedSpeechStopIsNotEmittedAndPreventsReorderedStart() {
        feed("input_audio_buffer.speech_stopped", "item_id" to "orphan")
        feed("input_audio_buffer.speech_started", "item_id" to "orphan")
        feed("$transcription.completed", "item_id" to "orphan", "transcript" to "text")
        assertEquals(listOf("done:orphan:text"), heard)
    }

    @Test fun ignoresOtherAndMalformedEvents() {
        feed("response.output_audio_transcript.delta", "item_id" to "a", "delta" to "x")
        feed("$transcription.delta", "delta" to "x")
        feed("$transcription.delta", "item_id" to "a", "delta" to 5)
        feed("$transcription.delta", "item_id" to "a", "delta" to "")
        feed("input_audio_buffer.speech_started", "item_id" to 5)
        assertEquals(emptyList<String>(), heard)
    }
}
