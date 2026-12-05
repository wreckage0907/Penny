package com.penny.app.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The Penny API could not answer a chat question (the screen offers Retry). */
class ChatUnavailable(message: String) : IOException(message)

/**
 * Backend slice B4: Penny AI on the Penny API's `POST /chat`
 * (backend/penny_api/chat.py). The server holds the Gemini key, grounds
 * the answer in the [AiContext] snapshot sent with the question, and polices
 * any proposal (positive, at most the unallocated cash, Emergency Fund only)
 * before it reaches the app. A proposal still needs the user's Confirm.
 *
 * The answer arrives whole, as one [ChatEvent.Text]; the S06 pending bubble
 * covers the wait. Any failure throws ([ChatUnavailable] or the transport's
 * [IOException]) so the screen shows its Retry notice.
 */
class HttpChatModel(
    private val baseUrl: String,
    private val token: () -> String?,
    client: OkHttpClient = pennyHttpClient(),
) : ChatModel {
    /** Same pool; a model answer can take far longer than OkHttp's 10 s default (the server allows Gemini 40 s). */
    private val client = client.newBuilder().readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS).build()

    override fun reply(question: String, context: AiContext): Flow<ChatEvent> = reply(question, context, emptyList())

    override fun reply(question: String, context: AiContext, history: List<ChatTurn>): Flow<ChatEvent> = flow {
        val body = requestBody(question, context, history).toString().toRequestBody(JSON_MEDIA)
        val request = Request.Builder().url("$baseUrl/chat").bearer(token()).post(body).build()
        val reply = client.send(request)
        if (reply.code != 200) throw ChatUnavailable("chat answered ${reply.code}: ${detailOf(reply.body)}")
        val json = try {
            Json.parseToJsonElement(reply.body) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: throw ChatUnavailable("chat answered something that is not a JSON object")
        val parts = (json["parts"] as? JsonArray)
            ?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?.takeIf { it.isNotEmpty() && it.all { p -> !p.isNullOrBlank() } }
            ?.map { it!! }
            ?: throw ChatUnavailable("chat answered no text")
        emit(ChatEvent.Text(parts))
        proposalOf(json["proposal"], context)?.let { emit(it) }
    }

    companion object {
        const val READ_TIMEOUT_S = 45L

        fun requestBody(question: String, context: AiContext, history: List<ChatTurn>): JsonObject = buildJsonObject {
            put("question", question)
            put("context", buildJsonObject {
                val plan = context.plan
                put("monthLabel", context.monthLabel)
                put("txCount", context.txCount)
                put("income", plan.income)
                put("spent", plan.spent)
                put("retained", plan.retained)
                put("needs", bucket(plan.needs))
                put("wants", bucket(plan.wants))
                put("sipRecorded", plan.sipRecorded)
                put("sipGoal", plan.sipGoal)
                put("goalAllocated", plan.goalAllocated)
                put("unallocated", plan.unallocated)
                put("foodSpend", context.foodSpend)
                put("cardDiningCount", context.cardDiningCount)
                put("cardDiningAvg", context.cardDiningAvg)
            })
            put("history", buildJsonArray {
                history.forEach { turn ->
                    add(buildJsonObject {
                        put("role", if (turn.fromUser) "user" else "model")
                        put("text", turn.text)
                    })
                }
            })
        }

        private fun bucket(b: BucketSummary) = buildJsonObject {
            put("actual", b.actual)
            put("target", b.target)
            put("remainder", b.remainder)
        }

        /** The only target a proposal may have: Confirm records an Emergency Fund GOAL. */
        const val PROPOSAL_TARGET = "Emergency Fund goal"

        /**
         * The server's proposal as the card the screen shows, or null. The
         * server already policed it; the same rules are checked again here
         * (defence in depth): a proposal this build cannot read, or one that
         * is not a positive amount of at most the snapshot's whole unallocated
         * rupees into the Emergency Fund, is dropped (never acted on), and the
         * answer's text still shows.
         */
        private fun proposalOf(raw: JsonElement?, context: AiContext): ChatEvent.Proposal? {
            if (raw == null || raw is JsonNull) return null
            val p = raw as? JsonObject ?: return null
            val amount = (p["amount"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return null
            val to = (p["toLabel"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
            if (!amount.isFinite() || amount <= 0.0 || to != PROPOSAL_TARGET) return null
            if (amount > kotlin.math.floor(context.plan.unallocated)) return null
            return ChatEvent.Proposal(amount, "Unallocated cash · ${Inr.plain(context.plan.unallocated)}", to)
        }

        private fun detailOf(body: String): String =
            try {
                ((Json.parseToJsonElement(body) as? JsonObject)?.get("detail") as? JsonPrimitive)?.contentOrNull
            } catch (e: SerializationException) {
                null
            } ?: "no detail"
    }
}
