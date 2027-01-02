package jp.nuits.muse.protocol

import org.json.JSONObject

/** Submission IDs settle work on the wire. The working indicator has its own lifetime. */
internal class VoiceTurns(private val emit: (VoiceCallEvent) -> Unit) {
    var listener: VoiceTurnListener? = null
    private var current: VoiceTurn? = null
    private var pendingHandoffs = false
    private var completedResponse = false
    private var interrupted = false
    private val responses = mutableListOf<String>()
    private var inputItem: String? = null
    private val suppressedItems = LinkedHashSet<String>()

    private val active = linkedMapOf<String, String>()
    private val settled = mutableMapOf<String, String>()
    private val retired = mutableSetOf<String>()
    private var awaitingCaller = false
    private var awaitingReply = false
    private var keptReply = false
    private var replyItem: String? = null
    private var replyResponse: String? = null
    private var openResponse: String? = null
    private var openSubmission: String? = null
    private var unmarked = false
    var latestResponseId: String? = null
        private set
    var working = false
        private set
    val busy get() = active.isNotEmpty()
    val isReplyDone get() = !awaitingReply && openResponse == null

    fun input(item: String?) {
        current = null
        inputItem = item
        interrupted = false
        pendingHandoffs = false
        completedResponse = false
        responses.clear()
    }

    private fun itemOf(submission: String) = active[submission] ?: settled[submission]

    fun isSuppressed(itemId: String) = itemId in suppressedItems

    /** Returns true only for the first suppression of this item. */
    fun suppress(itemId: String): Boolean {
        val fresh = !isSuppressed(itemId)
        if (fresh) {
            if (suppressedItems.size >= ReplyGate.MAX_IDS) {
                val it = suppressedItems.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            suppressedItems.add(itemId)
        }
        if (itemId == inputItem) input(null)
        if (itemId == replyItem) {
            awaitingReply = false
            if (replyResponse != null && replyResponse == openResponse) openResponse = null
        }
        for ((sub, item) in active) {
            if (item == itemId) retired.add(sub)
        }
        updateWorking()
        return fresh
    }

    fun completedIfDrained(drained: Boolean): VoiceTurn? {
        val turn = current ?: return null
        val turnActive = active.entries.any { (sub, item) -> item == turn.itemId && sub !in retired }
        if (interrupted || turnActive || pendingHandoffs || !completedResponse ||
            responses.isNotEmpty() || !drained
        ) {
            return null
        }
        current = null
        return turn
    }

    private fun updateWorking() {
        retired.retainAll(active.keys)
        val nextWorking = !awaitingCaller && active.keys.any { it !in retired }
        if (working != nextWorking) {
            working = nextWorking
            emit(VoiceCallEvent.WorkingChanged(nextWorking))
        }
    }

    /** Returns true only for fresh activity, never for replays or unidentified settlements. */
    fun turn(event: JSONObject): Boolean {
        val changed = if (event.getString("type") == "hatch.voice.turn_started") {
            start(event)
        } else {
            val id = ReplyGate.identifier(event.opt("response_message_id"))
            val repeat = id != null && (id in retired || id in settled)
            val matched = id != null && settle(id)
            if (!repeat) {
                val pending = event.opt("async_handoffs_pending")
                followBoundary(pending)
                if (pending is Int || pending is Long) {
                    val count = (pending as Number).toLong()
                    if (count >= 0) pendingHandoffs = count > 0
                }
            }
            matched
        }
        updateWorking()
        return changed
    }

    private fun start(event: JSONObject): Boolean {
        val id = requireNotNull(ReplyGate.identifier(event.opt("submission_message_id"))) { "Invalid voice turn identity" }
        val item = requireNotNull(ReplyGate.identifier(event.opt("item_id"))) { "Invalid voice turn identity" }
        val previous = active[id] ?: settled[id]
        if (previous != null) {
            require(previous == item) { "Conflicting voice turn identity" }
            return false
        }
        require(active.size < 64) { "Too many active voice turns" }
        val isSuppressed = item in suppressedItems
        if (!isSuppressed) {
            awaitingCaller = false
            if (item != replyItem && item !in active.values && item !in settled.values) {
                awaitingReply = true
                keptReply = false
                replyItem = item
                replyResponse = if (unmarked) openResponse else null
            }
            // Its response was announced first: the order must not change when the reply is over.
            if (awaitingReply && item == replyItem && id == openSubmission && openResponse != null) {
                replyResponse = openResponse
            }
        }
        val first = !isSuppressed && item !in active.values && item !in settled.values
        active[id] = item
        if (isSuppressed) retired.add(id)
        if (first && listener != null && item == inputItem) {
            val turn = VoiceTurn(item, id)
            current = turn
            listener?.onInputCommitted(turn)
        }
        return !isSuppressed
    }

    private fun settle(id: String): Boolean {
        val item = active[id] ?: return false
        val completed = active.keys.takeWhile { it != id }.filter { active[it] == item } + id
        require(settled.size + completed.size <= 1024) { "Too many settled voice turns" }
        for (key in completed) settled[key] = active.remove(key)!!
        if (item == replyItem && active.values.none { it == item }) {
            awaitingReply = false
            if (replyResponse != null && replyResponse == openResponse) openResponse = null
        }
        return true
    }

    private fun followBoundary(pending: Any?) {
        if (pending !is Int && pending !is Long) return
        val count = (pending as Number).toLong()
        if (count < 0) return
        awaitingCaller = count > 0
        val open = active.keys - retired
        if (count != 0L || open.isEmpty()) return
        val keep = awaitingReply && !keptReply
        retired += open.filter { !keep || active[it] != replyItem }
        if (keep) keptReply = true else awaitingReply = false
    }

    private fun completed(response: JSONObject?) = when (response?.opt("status")) {
        null, "completed" -> true
        else -> false
    }

    fun response(kind: String, response: JSONObject?) {
        val id = ReplyGate.identifier(response?.opt("id"))
        val submission = ReplyGate.identifier(response?.opt("submission_message_id"))
        if (listener != null && inputItem != null) {
            val submissionItem = submission?.let(::itemOf)
            val key = id.orEmpty()
            if (kind == "response.created" && (submission == null || submissionItem == inputItem)) {
                check(responses.size < 1024)
                responses.add(key)
            } else if (kind != "response.created" && (submissionItem == null || submissionItem == inputItem) && responses.remove(key)) {
                if (completed(response)) completedResponse = true else interrupted = true
            }
        }
        if (kind == "response.created") {
            latestResponseId = id
            openResponse = id
            openSubmission = submission
            unmarked = submission == null
            if (awaitingReply && id != null &&
                (submission == null || submission !in retired && active[submission] == replyItem)) {
                replyResponse = id
            }
            emit(VoiceCallEvent.ResponseStarted(id))
        } else {
            if (id != null) {
                if (id == openResponse) openResponse = null
                if (id == replyResponse) awaitingReply = false
            }
            emit(VoiceCallEvent.ResponseDone(id, response?.opt("status") as? String))
        }
    }
}
