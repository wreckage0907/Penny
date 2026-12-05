package com.penny.app

import com.penny.app.core.AuthState
import com.penny.app.core.Expense
import com.penny.app.core.ExpenseDashboardText
import com.penny.app.core.ExpenseService
import com.penny.app.core.FakeAuthService
import com.penny.app.core.FakeExpenseBackend
import com.penny.app.core.HttpAuthService
import com.penny.app.core.HttpUserDirectory
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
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

/** `penny.apiUrl` decides between the demo fakes and the Penny API (B1 + B2). */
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
        assertTrue(api.getExpenses(2026, month).toString().contains("BigBasket Monthly"))
        assertEquals(1, services.allocations.forMonth("demo", 2026, month).size)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a url wires real auth, directory and token-carrying expenses`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"2026":{"November":{}}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"message":"ok"}"""))
        val services = PennyServices.forApiUrl(server.url("/").toString(), { InMemorySessionStore(session) }, today)
        assertTrue(services.auth is HttpAuthService)
        assertTrue(services.users is HttpUserDirectory)
        assertEquals(AuthState.SignedIn(com.penny.app.core.PennyUser("uid-1", "ana@penny.app")), services.auth.state.value)

        val api = services.expenses("ana")
        assertTrue(api is ExpenseService)
        assertEquals("""{"2026":{"November":{}}}""", api.getExpenses(2026, month).toString())
        api.addExpense(Expense("Chai", 20.0, "Food & Dining", 2026, month))

        // The trailing '/' of the configured url is trimmed: no '//' paths.
        val get = server.takeRequest()
        assertEquals("/expenses/ana?year=2026&month=November", get.path)
        assertEquals("Bearer tok-1", get.getHeader("Authorization"))
        val post = server.takeRequest()
        assertEquals("/expenses/ana", post.path)
        assertEquals("Bearer tok-1", post.getHeader("Authorization"))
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
        val services = PennyServices.connected(server.url("").toString(), today = today)
        assertTrue(services.allocations.forMonth("demo", 2026, month).isEmpty())
        assertSame(services.expenses("demo"), services.expenses("demo"))
        assertTrue(services.expenses("demo") !== services.expenses("alice"))
        assertEquals(0, server.requestCount)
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
