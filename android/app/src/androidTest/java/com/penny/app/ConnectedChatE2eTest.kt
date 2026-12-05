package com.penny.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.penny.app.core.ExpenseDashboardText
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import com.penny.app.ui.PennyApp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Backend slice B4 on device: Penny AI asks the (scripted) Penny API's
 * POST /chat with the month snapshot and the thread so far, shows its
 * answer, and turns its proposal into the confirm card that records an
 * allocation on the server.
 */
class ConnectedChatE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private val chats = CopyOnWriteArrayList<JsonObject>()
    private val allocations = CopyOnWriteArrayList<String>()
    private val today = LocalDate.now()
    private val month = ExpenseDashboardText.initialMonth(today.monthValue)
    private val year = today.year

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.getHeader("Authorization") != "Bearer tok-1" -> json(401, """{"detail":"invalid-token"}""")
                    path == "/chat" -> {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        chats += body
                        if ((body["history"] as JsonArray).isEmpty()) {
                            json(200, """{"parts":["Your spending is on track."],"proposal":null}""")
                        } else {
                            json(200, """{"parts":["I can set ₹5,000 aside."],"proposal":{"amount":5000,"toLabel":"Emergency Fund goal"}}""")
                        }
                    }
                    path.startsWith("/expenses/ana") -> json(200,
                        """{"$year":{"$month":{"categories":{"Food & Dining":[{"name":"BigBasket","amount":3850.0}]}}}}""")
                    path.startsWith("/income/ana") -> json(200, """{"$year":{"$month":85000.0}}""")
                    path.startsWith("/allocations/ana") && request.method == "POST" -> {
                        allocations += request.body.readUtf8()
                        json(200, """{"message":"Allocation recorded"}""")
                    }
                    path.startsWith("/allocations/ana") -> json(200, """{"allocations":[]}""")
                    path.startsWith("/meta/ana") -> json(200, """{"entries":[]}""")
                    path == "/learn/me" -> json(200, """{"state":null}""")
                    path == "/onboarding/ana" ->
                        json(200, """{"user":{"firstName":"Ana","lastName":"Rao","email":"ana@penny.app","phone":"","coins":0}}""")
                    else -> json(404, """{"detail":"Not Found"}""")
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun ask(question: String) {
        compose.onNodeWithTag("ai-input").performTextInput(question)
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
    }

    @Test
    fun pennyAiAnswersFromTheApiWithTheThreadAndRecordsAConfirmedProposal() {
        val stored = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))
        val services = PennyServices.connected(server.url("").toString(), InMemorySessionStore(stored))
        compose.setContent { PennyApp(services) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("home-ai") }
        compose.onNodeWithTag("home-ai").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("ai-page") }

        ask("How is my budget?")
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("Your spending is on track.", substring = true) }
        val first = chats.single()
        assertEquals("How is my budget?", first["question"]!!.jsonPrimitive.content)
        // Grounded in the account's own month, from the API.
        val context = first["context"]!!.jsonObject
        assertEquals(85000.0, context["income"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(3850.0, context["spent"]!!.jsonPrimitive.content.toDouble(), 0.0)

        ask("Move 5000 to my emergency fund")
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("ai-action") }
        // The second question carries the first exchange, oldest first.
        assertEquals(
            Json.parseToJsonElement("""[{"role":"user","text":"How is my budget?"},{"role":"model","text":"Your spending is on track."}]"""),
            chats[1]["history"],
        )
        assertTrue(compose.onAllNodesWithTextExists("I can set ₹5,000 aside.", substring = true))
        // Nothing is recorded until the user confirms.
        assertTrue(allocations.isEmpty())

        compose.onNodeWithTag("ai-action-confirm").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("Allocation recorded: ₹5,000 → Emergency Fund goal.") }
        val recorded = Json.parseToJsonElement(allocations.single()).jsonObject
        assertEquals("GOAL", recorded["kind"]!!.jsonPrimitive.content)
        assertEquals(5000.0, recorded["amount"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }
}
