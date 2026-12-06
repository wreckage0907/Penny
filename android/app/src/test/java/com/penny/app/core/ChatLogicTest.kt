package com.penny.app.core

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penny AI thread logic (v2.1): the Dart fold semantics kept from
 * chatbot_page.dart, the proposal bubble, thread ids, and the grounded
 * canned replies (frame 13's numbers come from the AiContext, never
 * hard-coded).
 */
class ChatLogicTest {

    private fun demoContext() = AiContext(
        monthLabel = "Nov 2026",
        txCount = 18,
        plan = PlanMath.summary(
            PlanMonth(
                income = 85_000.0,
                categories = mapOf(
                    BudgetCategories.FOOD to (11_200.0 to 6),
                    BudgetCategories.RENT to (9_500.0 to 3),
                    BudgetCategories.SHOPPING to (5_450.0 to 2),
                    BudgetCategories.TRANSPORT to (3_100.0 to 4),
                    BudgetCategories.ENTERTAINMENT to (2_200.0 to 3),
                ),
                sipRecorded = 17_000.0,
                goalAllocated = 0.0,
            ),
        ),
        foodSpend = 11_200.0,
        cardDiningCount = 2,
        cardDiningAvg = 1_975.0,
    )

    @Test
    fun `parts fold gives every part a leading space, null parts are empty`() {
        assertEquals(" Hello", ChatLogic.partsText(listOf("Hello")))
        assertEquals(" there, friend.", ChatLogic.partsText(listOf("there,", "friend.")))
        assertEquals("  Spaced", ChatLogic.partsText(listOf(" Spaced")))
        assertEquals("", ChatLogic.partsText(emptyList()))
        assertEquals("", ChatLogic.partsText(null))
    }

    @Test
    fun `stream events accumulate into the newest Penny message exactly like the Dart fold`() {
        var msgs = ChatLogic.send(emptyList(), "hi")
        listOf(listOf("Hello"), listOf("there,", "friend."), listOf(" Spaced"), emptyList<String>()).forEach {
            msgs = ChatLogic.onTextEvent(msgs, it)
        }
        assertEquals(
            listOf(
                ChatLogic.Message(ChatLogic.Author.PENNY, " Hello there, friend.  Spaced"),
                ChatLogic.Message(ChatLogic.Author.USER, "hi"),
            ),
            msgs,
        )
        // A new user message in between makes the next event start a NEW Penny message.
        msgs = ChatLogic.onTextEvent(ChatLogic.send(msgs, "again"), listOf("Second"))
        assertEquals(" Second", msgs.first().text)
        assertEquals(4, msgs.size)
    }

    @Test
    fun `a proposal always starts its own bubble and never merges into text`() {
        var msgs = ChatLogic.send(emptyList(), "move it")
        msgs = ChatLogic.onTextEvent(msgs, listOf("Assumption…"))
        msgs = ChatLogic.onProposal(msgs, ChatLogic.Proposal(2_150.0, "Unallocated", "Emergency Fund goal"))
        val head = msgs.first()
        assertEquals(ChatLogic.Author.PENNY, head.author)
        assertEquals("", head.text)
        assertEquals(2_150.0, head.proposal!!.amount, 0.0)
        // A following text event starts a NEW bubble; the proposal stays intact below it.
        msgs = ChatLogic.onTextEvent(msgs, listOf("More text"))
        assertEquals(" More text", msgs[0].text)
        assertNull(msgs[0].proposal)
        assertEquals("", msgs[1].text)
        assertEquals(2_150.0, msgs[1].proposal!!.amount, 0.0)
        assertEquals(4, msgs.size)
    }

    @Test
    fun `thread ids count existing threads and the navbar pill shows the count`() {
        val ids = mutableListOf(ChatLogic.FIRST_THREAD)
        repeat(3) { ids += ChatLogic.newThreadId(ids) }
        assertEquals(listOf("Thread 1", "Thread 2", "Thread 3", "Thread 4"), ids)
        assertEquals("Threads · 4", ChatLogic.threadCountLabel(4))
        assertEquals("Threads · 2", ChatLogic.threadCountLabel(2))
    }

    @Test
    fun `budget check reply quotes the month's own numbers`() {
        val reply = AiReplies.budgetCheck(demoContext())
        assertEquals(
            "You retained ₹53,550 after spending. ₹17,000 is already recorded as SIP, " +
                "leaving ₹36,550 unallocated.\n" +
                "• Needs: ₹23,800 of ₹42,500 · ₹18,700 remainder\n" +
                "• Wants: ₹7,650 of ₹25,500 · ₹17,850 remainder\n" +
                "• SIP goal: ₹17,000 of ₹17,000 · 100%",
            reply,
        )
    }

    @Test
    fun `the editable assumption computes the card-dining swap`() {
        assertEquals(2_150.0, AiReplies.diningSwapSavings(demoContext()), 0.0) // 2 × (1,975 − 900)
        val none = demoContext().copy(cardDiningCount = 0)
        assertEquals(0.0, AiReplies.diningSwapSavings(none), 0.0)
        val cheap = demoContext().copy(cardDiningAvg = 500.0)
        assertEquals(0.0, AiReplies.diningSwapSavings(cheap), 0.0) // never negative
        assertTrue(
            AiReplies.assumption(demoContext()).contains("2 card dining transactions averaging ₹1,975"),
        )
        assertTrue(
            AiReplies.assumption(demoContext().copy(cardDiningCount = 1))
                .contains("1 card dining transaction averaging"),
        )
    }

    @Test
    fun `fake model streams sentence chunks of a keyword reply`() = runBlocking {
        val events = FakeChatModel(chunkDelayMs = 0).reply("How is my BUDGET looking?", demoContext()).toList()
        assertTrue(events.isNotEmpty())
        assertTrue(events.filterIsInstance<ChatEvent.Text>().all { it.parts.size == 1 })
        var msgs = ChatLogic.send(emptyList(), "How is my BUDGET looking?")
        events.forEach { event ->
            msgs = when (event) {
                is ChatEvent.Text -> ChatLogic.onTextEvent(msgs, event.parts)
                is ChatEvent.Proposal -> ChatLogic.onProposal(msgs, ChatLogic.Proposal(event.amount, event.fromLabel, event.toLabel))
            }
        }
        // The sentence split consumes the newline after "unallocated." (the
        // bullets carry no sentence-ending punctuation), and the fold adds
        // one leading space per chunk.
        assertEquals(" " + AiReplies.budgetCheck(demoContext()).replaceFirst("\n", " "), msgs.first().text)
        assertTrue(AiReplies.intro().startsWith("I'm Penny AI"))
    }

    @Test
    fun `moving savings into the emergency fund proposes an allocation`() = runBlocking {
        val events = FakeChatModel(chunkDelayMs = 0)
            .reply("Move that into my emergency fund?", demoContext())
            .toList()
        val proposal = events.filterIsInstance<ChatEvent.Proposal>().single()
        assertEquals(2_150.0, proposal.amount, 0.0)
        assertEquals("Unallocated cash · ₹36,550", proposal.fromLabel)
        assertEquals("Emergency Fund goal", proposal.toLabel)
    }

    @Test
    fun `a model without history support still answers when given history`() = runBlocking<Unit> {
        val events = FakeChatModel(chunkDelayMs = 0).reply("How is my budget?", demoContext(), listOf(ChatTurn(true, "hi"))).toList()
        assertEquals(FakeChatModel(chunkDelayMs = 0).reply("How is my budget?", demoContext()).toList(), events)
    }
}

/**
 * Backend slice B3: confirming a proposal reaches the server, so it can be
 * in flight or fail. A double tap must not record twice, a failure keeps
 * the card open, and Cancel cannot claim "no change" mid-record.
 */
class ChatProposalRecordingTest {
    private val proposal = ChatLogic.Proposal(2150.0, "Dining out", "Emergency Fund goal")
    private val thread = listOf(
        ChatLogic.Message(ChatLogic.Author.PENNY, "", proposal),
        ChatLogic.Message(ChatLogic.Author.USER, "Can I save more?"),
    )

    @Test
    fun `confirm marks the card recording and a second tap does nothing`() {
        val recording = ChatLogic.startRecording(thread, proposal)!!
        assertTrue(recording[0].recording)
        assertEquals(proposal, recording[0].proposal)
        assertNull(ChatLogic.startRecording(recording, proposal))
    }

    @Test
    fun `confirm on a card that is gone does nothing`() {
        assertNull(ChatLogic.startRecording(thread.drop(1), proposal))
    }

    @Test
    fun `recorded turns the card into the confirmation`() {
        val done = ChatLogic.recorded(ChatLogic.startRecording(thread, proposal)!!, proposal)
        assertEquals("Allocation recorded: ₹2,150 → Emergency Fund goal.", done[0].text)
        assertNull(done[0].proposal)
        assertEquals(thread[1], done[1])
    }

    @Test
    fun `a failure keeps the card with the message, and a retry clears it`() {
        val failed = ChatLogic.recordFailed(ChatLogic.startRecording(thread, proposal)!!, proposal)
        assertEquals(proposal, failed[0].proposal)
        assertEquals(ChatLogic.ALLOCATION_FAILED, failed[0].error)
        assertTrue(!failed[0].recording)
        val retry = ChatLogic.startRecording(failed, proposal)!!
        assertNull(retry[0].error)
        assertTrue(retry[0].recording)
    }

    @Test
    fun `two identical proposals are two cards - confirming one leaves the other`() {
        val twice = ChatLogic.onProposal(ChatLogic.onProposal(emptyList(), proposal), proposal)
        val (newer, older) = twice.map { it.proposal!! }
        assertTrue(newer != older)
        val recording = ChatLogic.startRecording(twice, older)!!
        assertEquals(listOf(false, true), recording.map { it.recording })
        val done = ChatLogic.recorded(recording, older)
        assertEquals(newer, done[0].proposal)
        assertNull(done[1].proposal)
        assertEquals(listOf(newer), ChatLogic.cancel(done, older).mapNotNull { it.proposal })
    }

    @Test
    fun `cancel closes the card, but not while its confirm is in flight`() {
        val cancelled = ChatLogic.cancel(thread, proposal)
        assertEquals("Allocation cancelled. No budget change was made.", cancelled[0].text)
        assertNull(cancelled[0].proposal)
        val recording = ChatLogic.startRecording(thread, proposal)!!
        assertEquals(recording, ChatLogic.cancel(recording, proposal))
    }

    // --- Backend slice B4: the thread a reply is grounded in ------------------

    @Test
    fun `history is the thread oldest first, without open cards, blank bubbles or padding`() {
        val card = ChatLogic.Proposal(2_150.0, "Unallocated cash · ₹36,550", "Emergency Fund goal")
        var thread = ChatLogic.send(emptyList(), "How is my budget?")
        thread = ChatLogic.onTextEvent(thread, listOf("You retained ₹53,550."))
        thread = ChatLogic.send(thread, "Move it to my emergency fund")
        thread = ChatLogic.onTextEvent(thread, listOf("Assumption you can edit."))
        thread = ChatLogic.onProposal(thread, card)
        thread = listOf(ChatLogic.Message(ChatLogic.Author.PENNY, "   ")) + thread
        assertEquals(
            listOf(
                ChatTurn(true, "How is my budget?"),
                // partsText's leading space is not part of what was said.
                ChatTurn(false, "You retained ₹53,550."),
                ChatTurn(true, "Move it to my emergency fund"),
                ChatTurn(false, "Assumption you can edit."),
            ),
            ChatLogic.historyFor(thread),
        )
        // A decided card's outcome is part of the conversation.
        val decided = ChatLogic.recorded(thread, thread.first { it.proposal != null }.proposal!!)
        assertEquals(ChatTurn(false, "Allocation recorded: ₹2,150 → Emergency Fund goal."), ChatLogic.historyFor(decided).last())
        assertEquals(emptyList<ChatTurn>(), ChatLogic.historyFor(emptyList()))
    }

    @Test
    fun `history keeps the last ten turns and caps each at the API's length`() {
        val thread = (1..13).map { ChatLogic.Message(ChatLogic.Author.USER, "q$it") }.reversed() +
            ChatLogic.Message(ChatLogic.Author.PENNY, "x".repeat(5_000))
        val history = ChatLogic.historyFor(thread)
        assertEquals(ChatLogic.HISTORY_TURNS, history.size)
        assertEquals((4..13).map { ChatTurn(true, "q$it") }, history)
        val long = ChatLogic.historyFor(listOf(ChatLogic.Message(ChatLogic.Author.PENNY, "y".repeat(5_000)))).single()
        assertEquals(ChatLogic.TURN_MAX_CHARS, long.text.length)
    }

}
