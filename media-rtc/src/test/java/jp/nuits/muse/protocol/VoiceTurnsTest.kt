package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceTurnsTest {
    private val events = mutableListOf<VoiceCallEvent>()
    private val turns = VoiceTurns { events.add(it) }

    private fun start(id: String, item: String = id) = turns.turn(JSONObject().put("type", "hatch.voice.turn_started")
        .put("submission_message_id", id).put("item_id", item))

    private fun settle(id: String?, pending: Any? = null) = turns.turn(JSONObject().put("type", "hatch.voice.turn_settled")
        .put("response_message_id", id).put("async_handoffs_pending", pending))

    private fun listen(): MutableList<VoiceTurn> {
        val committed = mutableListOf<VoiceTurn>()
        turns.listener = object : VoiceTurnListener {
            override fun onInputCommitted(turn: VoiceTurn) { committed.add(turn) }
        }
        return committed
    }

    private fun reply(id: String, submission: String, status: String = "completed") {
        val response = JSONObject().put("id", id).put("submission_message_id", submission)
        turns.response("response.created", response)
        turns.response("response.done", response.put("status", status))
    }

    @Test fun suppressedAndMalformedInputsDoNotCommit() {
        val committed = listen()
        turns.input("old")
        turns.input(null)
        start("a", "old")
        assertThrows(IllegalArgumentException::class.java) { start("", "new") }
        assertTrue(committed.isEmpty())
        assertNull(turns.completedIfDrained(true))
    }

    @Test fun cancelledFailedAndIncompleteResponsesCannotComplete() {
        listen()
        for (status in listOf("cancelled", "failed", "incomplete")) {
            turns.input(status)
            start(status)
            reply(status, status, status)
            settle(status)
            assertNull(turns.completedIfDrained(true))
        }
    }

    @Test fun previousTurnCannotFinishTheNextInput() {
        val committed = listen()
        turns.input("old")
        start("old")
        settle("old")
        turns.input("new")
        start("new")
        reply("late", "old")
        turns.response("response.created", JSONObject().put("id", "shared").put("submission_message_id", "new"))
        turns.response("response.done", JSONObject().put("id", "shared").put("submission_message_id", "old").put("status", "completed"))
        settle("new")
        assertNull(turns.completedIfDrained(true))
        turns.response("response.done", JSONObject().put("id", "shared").put("submission_message_id", "new").put("status", "completed"))
        assertEquals(committed.last(), turns.completedIfDrained(true))
    }

    @Test fun missingOrOutOfOrderReplyDoesNotCompletePrematurely() {
        listen()
        turns.input("item")
        start("item")
        settle("item")
        val response = JSONObject().put("id", "r")
        turns.response("response.done", response)
        assertNull(turns.completedIfDrained(true))
        turns.response("response.created", response)
        assertNull(turns.completedIfDrained(true))
        turns.response("response.completed", response)
        assertEquals(VoiceTurn("item", "item"), turns.completedIfDrained(true))
    }

    @Test fun inputReplacementInvalidatesPendingPlayback() {
        listen()
        turns.input("a")
        start("a")
        reply("r", "a")
        settle("a")
        assertNull(turns.completedIfDrained(false))
        turns.input(null)
        assertNull(turns.completedIfDrained(true))
    }

    @Test fun waitForAllResponsesAndPlaybackOfTheAcceptedInput() {
        val committed = mutableListOf<VoiceTurn>()
        turns.listener = object : VoiceTurnListener {
            override fun onInputCommitted(turn: VoiceTurn) { committed.add(turn) }
        }
        turns.input("i")
        start("a", "i")
        start("alias", "i")
        start("a", "i")
        assertEquals(listOf(VoiceTurn("i", "a")), committed)
        val response = JSONObject().put("id", "r")
        turns.response("response.created", response)
        settle("alias", 1)
        assertNull(turns.completedIfDrained(true))
        turns.response("response.done", response)
        assertNull(turns.completedIfDrained(true))
        turns.response("response.created", response)
        settle(null, 0)
        assertNull(turns.completedIfDrained(true))
        turns.response("response.completed", response)
        assertNull(turns.completedIfDrained(false))
        assertEquals(committed.single(), turns.completedIfDrained(true))
        assertNull(turns.completedIfDrained(true))
    }

    @Test fun retiredTurnDoesNotBlockCompletionAndOwnSettlementOrSuppressionClosesReply() {
        val committed = listen()
        // Retired older submission stays in active (busy == true, working == false)
        start("oldSub", "oldItem")
        turns.response("response.created", JSONObject().put("id", "rOld"))
        turns.response("response.done", JSONObject().put("id", "rOld"))
        settle(null, 0)
        assertTrue(turns.busy)
        assertFalse(turns.working)

        // New turn with two anonymous responses completes cleanly despite retired oldSub
        turns.input("newItem")
        start("newSub", "newItem")
        turns.response("response.created", JSONObject())
        turns.response("response.created", JSONObject())
        turns.response("response.done", JSONObject())
        settle("newSub", 0)
        assertNull(turns.completedIfDrained(true)) // second anonymous response still open
        turns.response("response.done", JSONObject())
        assertEquals(committed.single(), turns.completedIfDrained(true))

        // Own-turn settlement closes openResponse when response.done for r2 is omitted (#981)
        start("s2", "i2")
        turns.response("response.created", JSONObject().put("id", "r2").put("submission_message_id", "s2"))
        assertFalse(turns.isReplyDone)
        turns.response("response.done", JSONObject().put("id", "rz"))
        assertFalse(turns.isReplyDone)
        settle("s2", 0)
        assertTrue(turns.isReplyDone)

        // input_suppressed retires active turn and blocks late turn_started for the suppressed item
        start("s3", "sup1")
        assertTrue(turns.working)
        turns.suppress("sup1")
        assertFalse(turns.working)
        turns.suppress("sup2")
        assertFalse(start("s4", "sup2"))
        assertFalse(turns.working)
        // Replay of the suppressed submission stays ignored; conflicting item still throws.
        assertFalse(start("s4", "sup2"))
        assertThrows(IllegalArgumentException::class.java) { start("s4", "other") }
    }

    @Test fun aliasesSettleInOrderWithoutRemovingNewerWork() {
        assertTrue(start("a", "first"))
        assertTrue(start("b", "second"))
        assertTrue(start("alias", "first"))
        assertFalse(start("alias", "first"))
        assertTrue(settle("a", 0))
        assertFalse(settle("a", 0))
        assertTrue(turns.working)
        assertTrue(settle("alias", 0))
        assertTrue(turns.working)
        assertTrue(turns.busy)
        assertFalse(start("a", "first"))
        assertThrows(IllegalArgumentException::class.java) { start("a", "second") }
        assertTrue(settle("b"))
        assertFalse(turns.busy)
        assertEquals(listOf(VoiceCallEvent.WorkingChanged(true), VoiceCallEvent.WorkingChanged(false)), events)
    }

    @Test fun settlingClosesTheReplyWhicheverOfItsNoticesCameFirst() {
        for (announcedFirst in listOf(true, false)) {
            val id = "s$announcedFirst"
            val response = JSONObject().put("id", "r$announcedFirst").put("submission_message_id", id)
            if (announcedFirst) turns.response("response.created", response)
            start(id)
            if (!announcedFirst) turns.response("response.created", response)
            assertFalse(turns.isReplyDone)
            settle(id) // response.done never arrives.
            assertTrue("announcedFirst=$announcedFirst", turns.isReplyDone)
        }
        // Another submission's response stays open.
        turns.response("response.created", JSONObject().put("id", "other").put("submission_message_id", "elsewhere"))
        start("own")
        settle("own")
        assertFalse(turns.isReplyDone)
    }

    @Test fun approvalPausesIndicatorButUnidentifiedSettlementNeverRetiresTheActiveTurn() {
        start("a")
        for (bad in listOf(false, -1, "1", 1.5)) {
            assertFalse(settle(null, bad))
            assertTrue(turns.working)
        }
        assertFalse(settle(null, 1))
        assertFalse(turns.working)
        start("b")
        turns.response("response.created", JSONObject().put("id", "r").put("submission_message_id", "a"))
        turns.response("response.done", JSONObject().put("id", "r"))
        assertFalse(settle(null, 0))
        assertTrue(turns.working)
        turns.response("response.created", JSONObject().put("id", "r2"))
        turns.response("response.done", JSONObject().put("id", "r2"))
        assertFalse(settle(null, 0))
        assertFalse(turns.working)
        assertTrue(turns.busy)
        assertTrue(settle("b"))
        assertTrue(settle("a"))
        assertFalse(turns.busy)
    }

    @Test fun boundariesIncludeReplaysAtCapacityAndUtf8IdentityLimits() {
        assertEquals("日".repeat(42), ReplyGate.identifier("日".repeat(42)))
        for (bad in listOf("\u0000", "", "\uD800", "日".repeat(43))) {
            assertThrows(IllegalArgumentException::class.java) { start(bad) }
        }
        repeat(64) { start("t$it") }
        assertFalse(start("t0"))
        assertThrows(IllegalArgumentException::class.java) { start("t64") }
        repeat(64) { settle("t$it") }
        for (i in 64 until 1024) {
            start("t$i")
            assertTrue(settle("t$i"))
        }
        assertFalse(start("t1023"))
        start("t1024")
        assertThrows(IllegalArgumentException::class.java) { settle("t1024") }
    }
}
