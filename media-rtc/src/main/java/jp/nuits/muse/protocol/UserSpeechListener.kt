package jp.nuits.muse.protocol

import org.json.JSONObject

/**
 * Caller speech after [VoiceCallEvent.Ready]. Track captions by item ID, as utterances can overlap.
 * Callbacks run synchronously on the receive path. Keep them short. An exception ends the call.
 */
interface UserSpeechListener {
    fun onSpeechStarted(itemId: String) {}
    fun onSpeechStopped(itemId: String) {}

    /** Discard this item's caption, even if its final text was already delivered. */
    fun onSpeechSuppressed(itemId: String) {}

    /** The next piece of the text, often while the caller is still talking. */
    fun onTranscriptDelta(itemId: String, text: String) {}

    /** The whole text, or an empty one if nothing was recognized. It can arrive after Muse starts to reply. */
    fun onTranscriptDone(itemId: String, text: String) {}
}

/** Per-call state. A later utterance must not invalidate an earlier transcript. */
internal class UserSpeech(private val listener: UserSpeechListener, private val turns: VoiceTurns) {
    private class Item {
        var started = false
        var stopped = false
        var done = false
    }

    private val items = object : LinkedHashMap<String, Item>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Item>) = size > ReplyGate.MAX_IDS
    }

    fun suppressed(id: String) {
        items.remove(id)
        listener.onSpeechSuppressed(id)
    }

    fun onServerEvent(event: JSONObject) {
        val id = ReplyGate.identifier(event.opt("item_id")) ?: return
        if (turns.isSuppressed(id)) return
        when (val type = event.opt("type")) {
            "input_audio_buffer.speech_started" -> {
                val item = items.getOrPut(id) { Item() }
                if (item.started || item.stopped || item.done) return
                item.started = true
                listener.onSpeechStarted(id)
            }
            "input_audio_buffer.speech_stopped" -> {
                val item = items.getOrPut(id) { Item() }
                if (item.stopped) return
                item.stopped = true
                if (item.started) listener.onSpeechStopped(id)
            }
            "conversation.item.input_audio_transcription.delta" -> {
                val text = event.opt("delta") as? String
                if (!text.isNullOrEmpty() && items[id]?.done != true) listener.onTranscriptDelta(id, text)
            }
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed" -> {
                val item = items.getOrPut(id) { Item() }
                if (item.done) return
                item.done = true
                val text = if (type == "conversation.item.input_audio_transcription.completed") {
                    event.opt("transcript") as? String
                } else null
                listener.onTranscriptDone(id, text.orEmpty())
            }
        }
    }
}
