package jp.nuits.muse.protocol

/** The first accepted submission for a caller item. */
data class VoiceTurn(val itemId: String, val submissionMessageId: String)

/** Keep callbacks short. Interrupted turns have no successful completion callback. */
interface VoiceTurnListener {
    fun onInputCommitted(turn: VoiceTurn) {}
    fun onPlaybackCompleted(turn: VoiceTurn) {}
}

