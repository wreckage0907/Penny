package com.penny.app.core

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Port of `fetchQuestions` (mcqpage.dart:78-97). GET
 * `{base}/generate_questions/{chapter}?num_question={n}` (n defaults to 5,
 * mcqpage.dart:66; the backend ignores it and returns 10). No headers in
 * Flutter; B6: the Penny API's question bank wants the signed-in user's
 * token ([token], null = none, as before), and the call is main-safe
 * ([send] reads the body off the main thread; screens call it from Compose).
 * Success iff 200 AND a JSON object; EVERY failure — status, format, cast,
 * transport — is rethrown wrapped as 'Failed to load questions: $e', with
 * Dart's string rendering of the inner error (doubled "Exception: " prefix
 * for inner Exceptions, bare text for TypeErrors/StateErrors).
 */
class McqService(
    private val baseUrl: String,
    // Parity with slice 002: Dart never retries.
    private val client: OkHttpClient = pennyHttpClient(),
    private val token: () -> String? = { null },
) : McqApi {
    override suspend fun fetchQuestions(chapter: String, numQuestions: Int): McqChapter {
        try {
            val request = Request.Builder()
                .url("$baseUrl/generate_questions/$chapter?num_question=$numQuestions")
                .get()
                .bearer(token())
                .build()
            val reply = client.send(request)
            return interpret(reply.code, reply.body)
        } catch (e: McqApiException) {
            throw e
        } catch (e: CancellationException) {
            // A left screen cancels the fetch; that is not a load failure.
            throw e
        } catch (e: Exception) {
            throw McqApiException("Failed to load questions: ${dartRender(e)}")
        }
    }

    companion object {
        /**
         * The response half of fetchQuestions, shared with [FakeMcqBackend]
         * so both produce identical messages: exactly 200 + a JSON object,
         * every failure wrapped once more as 'Failed to load questions: $e'.
         */
        fun interpret(code: Int, body: String): McqChapter {
            try {
                if (code != 200) {
                    throw McqApiException("Failed to load questions: $code")
                }
                val element = Json.parseToJsonElement(body)
                if (element !is JsonObject) {
                    throw McqApiException("Invalid response format")
                }
                return McqChapter.fromJson(element)
            } catch (e: Exception) {
                throw McqApiException("Failed to load questions: ${dartRender(e)}")
            }
        }
    }
}
