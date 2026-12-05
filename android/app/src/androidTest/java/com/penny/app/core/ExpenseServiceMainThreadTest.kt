package com.penny.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Backend slice 1: screens call [ExpenseService] straight from Compose
 * (main dispatcher). A body that is still arriving when the headers land
 * used to be read on the main thread → NetworkOnMainThreadException,
 * swallowed by the screens as "no data" (category sheet showed 0
 * transactions against the real API). The service must be main-safe.
 */
class ExpenseServiceMainThreadTest {
    private lateinit var server: MockWebServer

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
    fun getExpensesIsMainSafeWhenTheBodyArrivesSlowly() = runBlocking<Unit> {
        val body = """{"2026":{"December":{"categories":{"Food & Dining":[{"name":"Swiggy","amount":1850.0}]}}}}"""
        server.enqueue(MockResponse().setBody(body).throttleBody(16, 50, TimeUnit.MILLISECONDS))
        val service = ExpenseService(server.url("").toString().trimEnd('/'), "demo")
        val result = withContext(Dispatchers.Main) { service.getExpenses(2026, "December") }
        assertEquals(body, result.toString())
    }

    @Test
    fun deleteIsMainSafeWhenTheBodyArrivesSlowly() = runBlocking<Unit> {
        server.enqueue(
            MockResponse().setBody("""{"message":"Expense deleted successfully."}""")
                .throttleBody(8, 50, TimeUnit.MILLISECONDS),
        )
        val service = ExpenseService(server.url("").toString().trimEnd('/'), "demo")
        withContext(Dispatchers.Main) { service.deleteExpense(2026, "December", "Food & Dining", "Swiggy") }
        assertEquals("DELETE", server.takeRequest().method)
    }
}
