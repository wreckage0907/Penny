package com.penny.app

import com.penny.app.core.AuthState
import com.penny.app.core.Expense
import com.penny.app.core.ExpenseDashboardText
import com.penny.app.core.ExpenseService
import com.penny.app.core.FakeAuthService
import com.penny.app.core.FakeExpenseBackend
import com.penny.app.core.HttpAuthService
import com.penny.app.core.HttpAllocationStore
import com.penny.app.core.HttpChatModel
import com.penny.app.core.HttpCourseContent
import com.penny.app.core.HttpStockMarket
import com.penny.app.core.FakeStockMarket
import com.penny.app.core.FakeCourseContent
import com.penny.app.core.McqService
import com.penny.app.core.FakeMcqBackend
import com.penny.app.core.HttpProfileImages
import com.penny.app.core.FakeProfileImages
import com.penny.app.core.FakeChatModel
import com.penny.app.core.HttpLearnStore
import com.penny.app.core.HttpTransactionMeta
import com.penny.app.core.HttpUserDirectory
import com.penny.app.core.LearnState
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/** `penny.apiUrl` decides between the demo fakes and the Penny API (B1–B5). */
class PennyServicesConnectedTest {
    private lateinit var server: MockWebServer
    private val today = LocalDate.of(2026, 11, 20)
    private val month = ExpenseDashboardText.initialMonth(11)
    private val session = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana"))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `blank url keeps the seeded all-fake demo world`() = runBlocking<Unit> {
        val services = PennyServices.forApiUrl("  ", today = today)
        val api = services.expenses("demo")
        assertTrue(api is FakeExpenseBackend)
        assertTrue(services.auth is FakeAuthService)
        assertTrue(services.chat is FakeChatModel)
        assertTrue(services.profileImages is FakeProfileImages)
        assertTrue(services.courses is FakeCourseContent)
        assertTrue(services.mcq is FakeMcqBackend)
        assertTrue(services.stocks is FakeStockMarket)
        assertTrue(api.getExpenses(2026, month).toString().contains("BigBasket Monthly"))
        assertEquals(1, services.allocations.forMonth("demo", 2026, month).size)
        assertEquals(0, server.requestCount)
    }

    /** Answers by path: B3's learning journey loads in the background on sign-in. */
    private fun route(learn: String = """{"state":null}""") {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return MockResponse().setResponseCode(200).setBody(when {
                    path == "/learn/me" -> learn
                    path.startsWith("/expenses/") && request.method == "GET" -> """{"2026":{"November":{}}}"""
                    path.startsWith("/allocations/") -> """{"allocations":[]}"""
                    else -> """{"message":"ok"}"""
                })
            }
        }
    }

    private fun requests() = generateSequence { server.takeRequest(0, TimeUnit.SECONDS) }.toList()

    @Test
    fun `a url wires real auth, directory and token-carrying expenses`() = runBlocking<Unit> {
        route()
        val services = PennyServices.forApiUrl(server.url("/").toString(), { InMemorySessionStore(session) }, today)
        assertTrue(services.auth is HttpAuthService)
        assertTrue(services.users is HttpUserDirectory)
        assertEquals(AuthState.SignedIn(com.penny.app.core.PennyUser("uid-1", "ana@penny.app")), services.auth.state.value)

        val api = services.expenses("ana")
        assertTrue(api is ExpenseService)
        assertEquals("""{"2026":{"November":{}}}""", api.getExpenses(2026, month).toString())
        api.addExpense(Expense("Chai", 20.0, "Food & Dining", 2026, month))

        // The trailing '/' of the configured url is trimmed: no '//' paths.
        val seen = requests().filter { it.path != "/learn/me" }
        val get = seen[0]
        assertEquals("/expenses/ana?year=2026&month=November", get.path)
        assertEquals("Bearer tok-1", get.getHeader("Authorization"))
        val post = seen[1]
        assertEquals("/expenses/ana", post.path)
        assertEquals("Bearer tok-1", post.getHeader("Authorization"))
    }

    @Test
    fun `a url wires B3's details, allocations and the account's own learning journey`() = runBlocking<Unit> {
        route(learn = """{"state":{"coins":315}}""")
        val services = PennyServices.forApiUrl(server.url("/").toString(), { InMemorySessionStore(session) }, today)
        assertTrue(services.meta is HttpTransactionMeta)
        assertTrue(services.allocations is HttpAllocationStore)
        assertTrue(services.learn is HttpLearnStore)
        assertTrue(services.chat is HttpChatModel)
        assertTrue(services.profileImages is HttpProfileImages)
        assertTrue(services.courses is HttpCourseContent)
        assertTrue(services.mcq is McqService)
        assertTrue(services.stocks is HttpStockMarket)
        // Loaded for the signed-in account, never the demo journey.
        val deadline = System.currentTimeMillis() + 5_000
        while (services.learn.state.value.coins != 315 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(LearnState(coins = 315), services.learn.state.value)
        assertEquals("Bearer tok-1", requests().single { it.path == "/learn/me" }.getHeader("Authorization"))
    }

    @Test
    fun `B6 lessons and questions and B7 market data are fetched as the signed-in account`() = runBlocking<Unit> {
        route()
        val services = PennyServices.forApiUrl(server.url("/").toString(), { InMemorySessionStore(session) }, today)
        services.courses.subfolders()
        runCatching { services.mcq.fetchQuestions("setting_financial_goals") }
        runCatching { services.stocks.live("AAPL") }
        val seen = requests().filter { it.path != "/learn/me" }
        assertEquals(listOf("/subfolder", "/generate_questions/setting_financial_goals?num_question=5", "/stocks/live?ticker=AAPL"),
            seen.map { it.path })
        assertTrue(seen.all { it.getHeader("Authorization") == "Bearer tok-1" })
    }

    @Test
    fun `signed out, expense calls carry no token`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"invalid-token"}"""))
        val services = PennyServices.connected(server.url("").toString(), InMemorySessionStore(), today)
        assertEquals(AuthState.SignedOut, services.auth.state.value)
        runCatching { services.expenses("ana").getExpenses(2026, month) }
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `connected mode seeds nothing locally and reuses one client per user`() = runBlocking<Unit> {
        route()
        val services = PennyServices.connected(server.url("").toString(), today = today)
        // Signed out: no journey (not the demo one) and nothing loaded.
        assertEquals(LearnState(), services.learn.state.value)
        // Allocations come from the server (B3), not a seeded fake.
        assertTrue(services.allocations.forMonth("demo", 2026, month).isEmpty())
        assertEquals(listOf("/allocations/demo?year=2026&month=November"), requests().map { it.path })
        assertSame(services.expenses("demo"), services.expenses("demo"))
        assertTrue(services.expenses("demo") !== services.expenses("alice"))
    }

    @Test
    fun `a malformed url fails fast instead of yielding an empty app`() {
        for (bad in listOf("10.0.2.2:8000", "/", "ftp://host", "http://")) {
            assertThrows(bad, IllegalArgumentException::class.java) { PennyServices.connected(bad, today = today) }
        }
        // Surrounding whitespace is tolerated.
        assertTrue(PennyServices.forApiUrl("  ${server.url("/")}  ", today = today).expenses("demo") is ExpenseService)
    }
}
