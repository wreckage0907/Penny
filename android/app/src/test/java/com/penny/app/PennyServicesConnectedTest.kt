package com.penny.app

import com.penny.app.core.Expense
import com.penny.app.core.ExpenseDashboardText
import com.penny.app.core.ExpenseService
import com.penny.app.core.FakeExpenseBackend
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/** Backend slice 1: `penny.apiUrl` decides between the demo fakes and the Penny API. */
class PennyServicesConnectedTest {
    private lateinit var server: MockWebServer
    private val today = LocalDate.of(2026, 11, 20)
    private val month = ExpenseDashboardText.initialMonth(11)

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
        val services = PennyServices.forApiUrl("  ", today)
        val api = services.expenses("demo")
        assertTrue(api is FakeExpenseBackend)
        assertTrue(api.getExpenses(2026, month).toString().contains("BigBasket Monthly"))
        assertEquals(1, services.allocations.forMonth("demo", 2026, month).size)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a url sends expenses and income to that api for the signed-in username`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"2026":{"November":{}}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"message":"ok"}"""))
        val services = PennyServices.forApiUrl(server.url("/").toString(), today)

        val api = services.expenses("demo")
        assertTrue(api is ExpenseService)
        assertEquals("""{"2026":{"November":{}}}""", api.getExpenses(2026, month).toString())
        api.addExpense(Expense("Chai", 20.0, "Food & Dining", 2026, month))

        // The trailing '/' of the configured url is trimmed: no '//' paths.
        assertEquals("/expenses/demo?year=2026&month=November", server.takeRequest().path)
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/expenses/demo", post.path)
    }

    @Test
    fun `connected mode seeds nothing locally and reuses one client per user`() = runBlocking<Unit> {
        val services = PennyServices.connected(server.url("").toString(), today)
        assertTrue(services.allocations.forMonth("demo", 2026, month).isEmpty())
        assertSame(services.expenses("demo"), services.expenses("demo"))
        assertTrue(services.expenses("demo") !== services.expenses("alice"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a malformed url fails fast instead of yielding an empty app`() {
        for (bad in listOf("10.0.2.2:8000", "/", "ftp://host", "http://")) {
            assertThrows(bad, IllegalArgumentException::class.java) { PennyServices.connected(bad, today) }
        }
        // Surrounding whitespace is tolerated.
        assertTrue(PennyServices.forApiUrl("  ${server.url("/")}  ", today).expenses("demo") is ExpenseService)
    }
}
