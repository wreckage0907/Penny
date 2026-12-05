package com.penny.app.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Backend slice B4: [HttpChatModel] on POST /chat (backend/penny_api/chat.py). */
class HttpChatModelTest {
    private lateinit var server: MockWebServer
    private var token: String? = "tok-1"

    private val context = AiContext(
        monthLabel = "Nov 2026",
        txCount = 18,
        plan = PlanSummary(
            income = 85_000.0, spent = 31_450.0, retained = 53_550.0,
            needs = BucketSummary("Needs", 50, 20_700.0, 42_500.0, 21_800.0, 0.49),
            wants = BucketSummary("Wants", 30, 10_750.0, 25_500.0, 14_750.0, 0.42),
            sipRecorded = 17_000.0, sipGoal = 17_000.0, goalAllocated = 0.0, unallocated = 36_550.5,
        ),
        foodSpend = 11_200.0,
        cardDiningCount = 2,
        cardDiningAvg = 1_975.0,
    )

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun model() = HttpChatModel(server.url("").toString().trimEnd('/'), { token })
    private fun reply(code: Int, body: String) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun ask(history: List<ChatTurn> = emptyList()) =
        runBlocking { model().reply("How is my budget?", context, history).toList() }

    @Test
    fun `the question, the month snapshot and the thread are posted with the token`() {
        reply(200, """{"parts":["You retained ₹53,550."],"proposal":null}""")
        val events = ask(listOf(ChatTurn(true, "Hi"), ChatTurn(false, "Hello!")))
        assertEquals(listOf(ChatEvent.Text(listOf("You retained ₹53,550."))), events)

        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/chat", request.path)
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        val expected = Json.parseToJsonElement("""{
            "question": "How is my budget?",
            "context": {
                "monthLabel": "Nov 2026", "txCount": 18,
                "income": 85000.0, "spent": 31450.0, "retained": 53550.0,
                "needs": {"actual": 20700.0, "target": 42500.0, "remainder": 21800.0},
                "wants": {"actual": 10750.0, "target": 25500.0, "remainder": 14750.0},
                "sipRecorded": 17000.0, "sipGoal": 17000.0, "goalAllocated": 0.0, "unallocated": 36550.5,
                "foodSpend": 11200.0, "cardDiningCount": 2, "cardDiningAvg": 1975.0
            },
            "history": [{"role": "user", "text": "Hi"}, {"role": "model", "text": "Hello!"}]
        }""")
        assertEquals(expected, Json.parseToJsonElement(request.body.readUtf8()))
    }

    @Test
    fun `a policed proposal becomes the confirm card, drawn from the unallocated cash`() {
        reply(200, """{"parts":["I can set ₹5,000 aside."],"proposal":{"amount":5000,"toLabel":"Emergency Fund goal"}}""")
        assertEquals(
            listOf(
                ChatEvent.Text(listOf("I can set ₹5,000 aside.")),
                ChatEvent.Proposal(5_000.0, "Unallocated cash · ₹36,550.50", "Emergency Fund goal"),
            ),
            ask(),
        )
    }

    @Test
    fun `a proposal of exactly the whole unallocated rupees is kept`() {
        reply(200, """{"parts":["All of it."],"proposal":{"amount":36550,"toLabel":"Emergency Fund goal"}}""")
        assertEquals(ChatEvent.Proposal(36_550.0, "Unallocated cash · ₹36,550.50", "Emergency Fund goal"), ask().last())
    }

    @Test
    fun `a proposal this build cannot read or that breaks the rules is dropped, and the text still shows`() {
        val unreadable = listOf(
            """{"amount":"5000","toLabel":"Emergency Fund goal"}""",
            """{"amount":true,"toLabel":"Emergency Fund goal"}""",
            """{"amount":0,"toLabel":"Emergency Fund goal"}""",
            """{"amount":-5,"toLabel":"Emergency Fund goal"}""",
            """{"amount":5000}""",
            """{"amount":5000,"toLabel":" "}""",
            """{"amount":5000,"toLabel":7}""",
            // OC review: the server's rules, checked again in the app.
            """{"amount":5000,"toLabel":"Crypto"}""",
            """{"amount":36551,"toLabel":"Emergency Fund goal"}""", // > floor(₹36,550.50)
            """{"amount":9900000,"toLabel":"Emergency Fund goal"}""",
            """[5000]""",
            """"5000"""",
        )
        for (proposal in unreadable) {
            reply(200, """{"parts":["Sure."],"proposal":$proposal}""")
            assertEquals(proposal, listOf(ChatEvent.Text(listOf("Sure."))), ask())
        }
    }

    @Test
    fun `every failure throws, so the screen offers Retry`() {
        for ((code, detail) in listOf(429 to "chat-rate-limited", 503 to "chat-unavailable", 502 to "chat-failed", 401 to "invalid-token")) {
            reply(code, """{"detail":"$detail"}""")
            val e = assertThrows(ChatUnavailable::class.java) { ask() }
            assertTrue(e.message!!, e.message!!.contains("$code") && e.message!!.contains(detail))
        }
        for (body in listOf("not json", "[]", """{"parts":[]}""", """{"parts":[""]}""", """{"parts":[7]}""", """{"parts":"hi"}""", "{}")) {
            reply(200, body)
            assertThrows(body, ChatUnavailable::class.java) { ask() }
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertThrows(IOException::class.java) { ask() }
    }

    @Test
    fun `signed out, the question goes without a token and the server's 401 throws`() {
        token = null
        reply(401, """{"detail":"not-authenticated"}""")
        assertThrows(ChatUnavailable::class.java) { ask() }
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Authorization"))
    }

    @Test
    fun `a slow answer is waited for longer than OkHttp's 10 s default`() {
        assertEquals(45L, HttpChatModel.READ_TIMEOUT_S)
        val client = pennyHttpClient()
        val field = HttpChatModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        val used = field.get(HttpChatModel("http://x", { null }, client)) as okhttp3.OkHttpClient
        assertEquals(45_000, used.readTimeoutMillis)
        // Shares the app's pool (and its keep-alive below uvicorn's).
        assertTrue(used.connectionPool === client.connectionPool)
    }
}
