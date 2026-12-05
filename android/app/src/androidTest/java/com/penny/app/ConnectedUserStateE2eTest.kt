package com.penny.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.penny.app.core.ExpenseDashboardText
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import com.penny.app.ui.BudgetScreen
import com.penny.app.ui.PennyApp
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
 * Backend slice B3 on device: the connected app reads the account's own
 * allocations, transaction details and learning journey from the (scripted)
 * Penny API, instead of the demo fakes every account used to see.
 */
class ConnectedUserStateE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val today = LocalDate.now()
    private val month = ExpenseDashboardText.initialMonth(today.monthValue)
    private val year = today.year

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                val path = request.path.orEmpty()
                return when {
                    request.getHeader("Authorization") != "Bearer tok-1" -> json(401, """{"detail":"invalid-token"}""")
                    path == "/auth/me" ->
                        json(200, """{"uid":"uid-1","email":"ana@penny.app","claims":{"username":"ana","fullName":"Ana Rao"}}""")
                    path.startsWith("/expenses/ana") -> json(200,
                        """{"$year":{"$month":{"categories":{"Food & Dining":[{"name":"BigBasket","amount":3850.0}]}}}}""")
                    path.startsWith("/income/ana") -> json(200, """{"$year":{"$month":85000.0}}""")
                    path.startsWith("/allocations/ana") -> json(200,
                        """{"allocations":[{"kind":"SIP","label":"Monthly SIP","amount":17000.0,"year":$year,"month":"$month"}]}""")
                    path.startsWith("/meta/ana") -> json(200,
                        """{"entries":[{"category":"Food & Dining","name":"BigBasket","day":18,"subcategory":"Groceries","payment":"UPI"}]}""")
                    path == "/learn/me" && request.method == "GET" ->
                        json(200, """{"state":{"coins":315,"streakDays":3,"lastActiveDay":"$today"}}""")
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

    private fun services(): PennyServices {
        val stored = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))
        return PennyServices.connected(server.url("").toString(), InMemorySessionStore(stored))
    }

    @Test
    fun homeAndProfileShowTheAccountsOwnSipAndLearningJourney() {
        val services = services()
        compose.setContent { PennyApp(services) }

        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("₹17,000 SIP recorded", substring = true) }
        compose.onNodeWithTag("nav-profile").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("◈ 315 coins") }
        assertTrue(compose.onAllNodesWithTextExists("🔥 3-day streak"))
        assertEquals(315, services.learn.state.value.coins)
        assertTrue(seen.any { it.path == "/allocations/ana?year=$year&month=$month" })
        // Nothing changed, so nothing was saved.
        assertTrue(seen.none { it.method == "PUT" })
    }

    @Test
    fun aTransactionRowShowsItsSavedDayDetailAndPayment() {
        val services = services()
        compose.setContent { BudgetScreen(services, navigate = {}, today = today) }

        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("budget-category-0") }
        compose.onNodeWithTag("budget-category-0").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("18 ${month.take(3)} · Groceries · UPI") }
        // One month of details, fetched once for every row and reload.
        assertEquals(1, seen.count { it.path.orEmpty().startsWith("/meta/ana") })
    }
}
