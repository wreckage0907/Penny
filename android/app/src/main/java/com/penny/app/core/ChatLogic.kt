package com.penny.app.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The Penny AI seam (artboard frame 13 + S06). The Flutter page called
 * Gemini from the app with a bundled key — still a maintainer security
 * decision — so screens depend on this interface and the app ships a fake.
 *
 * v2.1 changes the contract deliberately: replies are grounded in an
 * [AiContext] snapshot of the user's month (source note, real numbers),
 * and the model may propose a STRUCTURED allocation ([ChatEvent.Proposal])
 * which the screen renders as an action card with Cancel/Confirm — no
 * mutation happens without that confirmation.
 */
interface ChatModel {
    fun reply(question: String, context: AiContext): Flow<ChatEvent>

    /**
     * Backend slice B4: [history] is the thread so far, oldest first
     * ([ChatLogic.historyFor]). Models that answer each question on its own
     * (the fake) ignore it.
     */
    fun reply(question: String, context: AiContext, history: List<ChatTurn>): Flow<ChatEvent> =
        reply(question, context)
}

/** One earlier turn of a thread, as the model sees it. */
data class ChatTurn(val fromUser: Boolean, val text: String)

/** A bot turn: streamed text, or a confirm-before-acting proposal. */
sealed interface ChatEvent {
    data class Text(val parts: List<String>) : ChatEvent
    data class Proposal(val amount: Double, val fromLabel: String, val toLabel: String) : ChatEvent
}

/** The month snapshot the fake grounds its answers in. */
data class AiContext(
    val monthLabel: String,
    val txCount: Int,
    val plan: PlanSummary,
    val foodSpend: Double,
    val cardDiningCount: Int,
    val cardDiningAvg: Double,
)

/**
 * Canned Penny AI replies computed from the live [AiContext] — the numbers
 * on screen are always the budget's own, never hard-coded. Streamed in
 * sentence chunks with a small delay so the incremental path runs and the
 * S06 pending state is observable.
 */
class FakeChatModel(private val chunkDelayMs: Long = 120) : ChatModel {
    override fun reply(question: String, context: AiContext): Flow<ChatEvent> = flow {
        val q = question.lowercase()
        val events: List<ChatEvent> = when {
            "budget" in q || "50/30/20" in q -> listOf(ChatEvent.Text(listOf(AiReplies.budgetCheck(context))))
            ("move" in q || "put" in q) && "emergency" in q ->
                listOf(ChatEvent.Text(listOf(AiReplies.assumption(context))), ChatEvent.Proposal(
                    amount = AiReplies.diningSwapSavings(context),
                    fromLabel = "Unallocated cash · ${Inr.plain(context.plan.unallocated)}",
                    toLabel = "Emergency Fund goal",
                ))
            "cut" in q && "food" in q -> listOf(ChatEvent.Text(listOf(AiReplies.cutFood(context))))
            "sip" in q || "invest" in q -> listOf(ChatEvent.Text(listOf(AiReplies.sip(context))))
            else -> listOf(ChatEvent.Text(listOf(AiReplies.intro())))
        }
        for (event in events) {
            if (event is ChatEvent.Text) {
                event.parts.first().split(Regex("(?<=[.!?])\\s+")).forEach { sentence ->
                    delay(chunkDelayMs)
                    emit(ChatEvent.Text(listOf(sentence)))
                }
            } else {
                delay(chunkDelayMs)
                emit(event)
            }
        }
    }
}

/** Pure reply text; every number comes from the context. */
object AiReplies {
    /** Frame 13's first answer. */
    fun budgetCheck(context: AiContext): String {
        val plan = context.plan
        return "You retained ${Inr.plain(plan.retained)} after spending. " +
            "${Inr.plain(plan.sipRecorded)} is already recorded as SIP, leaving " +
            "${Inr.plain(plan.unallocated)} unallocated.\n" +
            "• Needs: ${Inr.plain(plan.needs.actual)} of ${Inr.plain(plan.needs.target)} · " +
            "${Inr.plain(plan.needs.remainder)} remainder\n" +
            "• Wants: ${Inr.plain(plan.wants.actual)} of ${Inr.plain(plan.wants.target)} · " +
            "${Inr.plain(plan.wants.remainder)} remainder\n" +
            "• SIP goal: ${Inr.plain(plan.sipRecorded)} of ${Inr.plain(plan.sipGoal)} · " +
            Inr.share0(plan.sipRecorded, plan.sipGoal)
    }

    /** The editable assumption (frame 13 chat-tip): 2 home meals at ₹900. */
    const val HOME_MEAL_COST = 900.0

    fun diningSwapSavings(context: AiContext): Double {
        if (context.cardDiningCount == 0) return 0.0
        return context.cardDiningCount * (context.cardDiningAvg - HOME_MEAL_COST).coerceAtLeast(0.0)
    }

    fun assumption(context: AiContext): String {
        val savings = diningSwapSavings(context)
        return "Assumption you can edit: your ${Plurals.of(context.cardDiningCount, "card dining transaction")} " +
            "averaging ${Inr.plain(context.cardDiningAvg)}. If home meals cost ${Inr.plain(HOME_MEAL_COST)} " +
            "each instead, estimated savings are ${Inr.plain(savings)}. Actual savings will vary."
    }

    fun cutFood(context: AiContext): String =
        "Your Food & Dining spend is ${Inr.plain(context.foodSpend)} this month. " +
            "The card dining transactions are the easiest to trim first — cooking the same meals " +
            "at home is where the assumption in my earlier estimate came from."

    fun sip(context: AiContext): String {
        val monthly = context.plan.sipRecorded
        val value = SipIllustration.futureValue(monthly, 120, 0.12)
        return "Your recorded SIP is ${Inr.plain(monthly)} a month. Left alone for 10 illustrative " +
            "years at an assumed 12% it would compound to about ${Inr.lakh(value)} before tax and fees. " +
            "Returns are not guaranteed; this is not personalized investment advice."
    }

    fun intro(): String =
        "I'm Penny AI. I read your saved budget and answer with your own numbers. " +
            "Ask about your spending, your plan, or your SIP."

    /** The standing caution under every action card (frame 13). */
    const val CAUTION = "Penny AI can make mistakes. Check figures before acting. " +
        "Financial guidance is informational, not personalized investment advice."

    /** The S06 pending bubble. */
    const val THINKING = "Penny is thinking…"
    const val THINKING_NOTE = "Reading your saved snapshot. You can keep typing or leave this thread."
}

/** Thread logic of the Penny AI screen (chatbot_page.dart's fold, v2.1). */
object ChatLogic {
    const val TITLE = "Penny AI"
    const val HINT = "Ask about spending or SIPs…"
    const val FIRST_THREAD = "Thread 1"

    enum class Author { USER, PENNY }

    /** [id] tells two otherwise identical cards apart ([onProposal] assigns it). */
    data class Proposal(val amount: Double, val fromLabel: String, val toLabel: String, val id: Int = 0)

    /**
     * [recording]: the proposal's Confirm is in flight (further taps do
     * nothing); [error]: the last Confirm failed and the card stays open.
     */
    data class Message(
        val author: Author,
        val text: String,
        val proposal: Proposal? = null,
        val recording: Boolean = false,
        val error: String? = null,
    )

    /** Backend slice B3: recording can fail now that it reaches the server. */
    const val ALLOCATION_FAILED = "Could not record the allocation. Check your connection and try again."

    fun allocationRecorded(proposal: Proposal): String =
        "Allocation recorded: ${Inr.plain(proposal.amount)} → ${proposal.toLabel}."

    /** `event.content?.parts?.fold("", (p, c) => "$p ${c.text}") ?? ""` — every part gets a leading space. */
    fun partsText(parts: List<String>?): String = parts?.fold("") { previous, current -> "$previous $current" } ?: ""

    /** Sending: the user's message is prepended (the list is newest-first). */
    fun send(messages: List<Message>, text: String): List<Message> = listOf(Message(Author.USER, text)) + messages

    /** The most turns of a thread a reply is grounded in (B4). */
    const val HISTORY_TURNS = 10

    /** The longest text one turn may carry: the Penny API's limit. */
    const val TURN_MAX_CHARS = 4000

    /**
     * The thread so far as model turns, oldest first, for the reply to
     * [messages] (newest first, the question not yet added): the last
     * [HISTORY_TURNS] messages that have text. Action cards still open carry
     * no text; a decided card's outcome ("Allocation recorded…") does.
     */
    fun historyFor(messages: List<Message>): List<ChatTurn> =
        messages.asSequence()
            .filter { it.proposal == null && it.text.isNotBlank() }
            .take(HISTORY_TURNS)
            .map { ChatTurn(it.author == Author.USER, it.text.trim().take(TURN_MAX_CHARS)) }
            .toList()
            .asReversed()

    /** One streamed text event: append to the newest Penny message, else prepend one. */
    fun onTextEvent(messages: List<Message>, parts: List<String>?): List<Message> {
        val response = partsText(parts)
        val last = messages.firstOrNull()
        return if (last != null && last.author == Author.PENNY && last.proposal == null) {
            listOf(last.copy(text = last.text + response)) + messages.drop(1)
        } else {
            listOf(Message(Author.PENNY, response)) + messages
        }
    }

    /** A proposal always starts its own bubble (it renders as an action card). */
    fun onProposal(messages: List<Message>, proposal: Proposal): List<Message> =
        // The thread only grows, so its length is unique among its cards.
        listOf(Message(Author.PENNY, "", proposal.copy(id = messages.size))) + messages

    /**
     * Confirm tapped: null when [proposal]'s card is gone or already
     * recording (a double tap must not record the allocation twice),
     * otherwise the messages with that card marked as recording.
     */
    fun startRecording(messages: List<Message>, proposal: Proposal): List<Message>? {
        val i = messages.indexOfFirst { it.proposal == proposal }
        if (i < 0 || messages[i].recording) return null
        return messages.toMutableList().also { it[i] = it[i].copy(recording = true, error = null) }
    }

    /** The allocation was recorded: the card becomes the confirmation text. */
    fun recorded(messages: List<Message>, proposal: Proposal): List<Message> =
        messages.map {
            if (it.proposal == proposal) it.copy(text = allocationRecorded(proposal), proposal = null, recording = false) else it
        }

    /**
     * Cancel tapped: the card becomes the cancellation text, unless its
     * Confirm is already in flight (the allocation may be recorded).
     */
    fun cancel(messages: List<Message>, proposal: Proposal): List<Message> =
        messages.map {
            if (it.proposal == proposal && !it.recording) {
                it.copy(text = "Allocation cancelled. No budget change was made.", proposal = null, error = null)
            } else it
        }

    /** Recording failed: the card stays, with the failure, ready to retry. */
    fun recordFailed(messages: List<Message>, proposal: Proposal): List<Message> =
        messages.map { if (it.proposal == proposal) it.copy(recording = false, error = ALLOCATION_FAILED) else it }

    /** _startNewChat: the count BEFORE inserting, like the Flutter page. */
    fun newThreadId(existing: Collection<String>): String = "Thread ${existing.size + 1}"

    /** The navbar pill (frame 13): "Threads · 2". */
    fun threadCountLabel(count: Int): String = "Threads · $count"
}
