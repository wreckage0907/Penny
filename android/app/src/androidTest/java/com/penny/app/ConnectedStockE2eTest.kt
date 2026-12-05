package com.penny.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import com.penny.app.ui.PennyApp
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Backend slice B7 on device: the stock page asks the (scripted) Penny API
 * for the session's bars on open, for another ticker when one is picked,
 * and for a historical range when a range is tapped, all as the signed-in
 * account.
 */
class ConnectedStockE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<String>()
    private val bars =
        """{"2026-12-04 09:30:00":{"Open":1.0,"High":1.0,"Low":1.0,"Close":101.5,"Volume":1,"Dividends":0.0,"Stock Splits":0.0},""" +
            """"2026-12-04 09:31:00":{"Open":1.0,"High":1.0,"Low":1.0,"Close":102.25,"Volume":1,"Dividends":0.0,"Stock Splits":0.0}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (request.getHeader("Authorization") != "Bearer tok-1") return json(401, """{"detail":"invalid-token"}""")
                seen += path
                return when {
                    path.startsWith("/stocks/") -> json(200, bars)
                    path.startsWith("/onboarding/ana") ->
                        json(200, """{"user":{"firstName":"Ana","lastName":"Rao","email":"ana@penny.app","phone":"","coins":0}}""")
                    path.startsWith("/expenses/ana") || path.startsWith("/income/ana") -> json(200, "{}")
                    path.startsWith("/allocations/ana") -> json(200, """{"allocations":[]}""")
                    path.startsWith("/prof/ana") -> json(200, """{"url":null}""")
                    path == "/learn/me" -> json(200, """{"state":null}""")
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

    @Test
    fun theStockPageChartsTheApisBarsForTheTickerAndRange() {
        val session = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))
        val services = PennyServices.connected(server.url("").toString(), InMemorySessionStore(session))
        compose.setContent { PennyApp(services) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("nav-profile") }
        compose.onNodeWithTag("nav-profile").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("profile-page") }
        compose.onNodeWithTag("tools-stocks").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("stock-page") }
        compose.waitUntil(10_000) { "/stocks/live?ticker=AAPL" in seen }

        compose.onNodeWithTag("stock-search").performClick()
        compose.onNodeWithTag("search-query").performTextInput("nifty")
        compose.onNodeWithTag("search-result-^NSEI").performClick()
        compose.waitUntil(10_000) { "/stocks/live?ticker=%5ENSEI" in seen }

        compose.onNodeWithTag("stock-range-1W").performScrollTo().performClick()
        compose.waitUntil(10_000) { seen.any { it.startsWith("/stocks/historical?ticker=%5ENSEI&start_date=") } }
        compose.onNodeWithTag("stock-chart").assertIsDisplayed()
        val week = seen.first { it.startsWith("/stocks/historical") }
        assertTrue(week, Regex("""start_date=\d{4}-\d{2}-\d{2}&end_date=\d{4}-\d{2}-\d{2}$""").containsMatchIn(week))
    }
}
