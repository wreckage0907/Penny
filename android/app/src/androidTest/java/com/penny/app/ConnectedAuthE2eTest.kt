package com.penny.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.penny.app.core.AuthState
import com.penny.app.core.HttpAuthService
import com.penny.app.core.InMemorySessionStore
import com.penny.app.ui.PennyApp
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Backend slice B2 on device: the app wired to a (scripted) Penny API.
 * Login goes to the server as typed; Google / Phone OTP say they are not
 * available yet instead of starting a flow that cannot finish.
 */
class ConnectedAuthE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val session =
        """{"uid":"uid-1","email":"ana@penny.app","token":"tok-1","claims":{"username":"ana","fullName":"Ana Rao"}}"""

    private val halfway = """{"uid":"uid-2","email":"new@penny.app","token":"tok-2","claims":{}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                val path = request.path.orEmpty()
                return when {
                    path == "/auth/login" -> {
                        val body = request.body.readUtf8()
                        when {
                            body.contains("\"password\":\"penny123\"") -> json(200, session)
                            // An account whose sign-up stopped before onboarding.
                            body.contains("\"password\":\"halfway1\"") -> json(200, halfway)
                            else -> json(401, """{"detail":"invalid-credential"}""")
                        }
                    }
                    path == "/auth/me" && request.getHeader("Authorization") == "Bearer tok-2" ->
                        json(200, """{"uid":"uid-2","email":"new@penny.app","claims":{}}""")
                            .setHeadersDelay(400, TimeUnit.MILLISECONDS)
                    // Real-network latency: the root flips to Home (disposing the
                    // login screen) while this claims read is still in flight.
                    path == "/auth/me" -> json(200, """{"uid":"uid-1","email":"ana@penny.app","claims":{"username":"ana","fullName":"Ana Rao"}}""")
                        .setHeadersDelay(400, TimeUnit.MILLISECONDS)
                    path.startsWith("/expenses/ana") -> json(200, "{}")
                    path.startsWith("/income/ana") -> json(200, "{}")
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

    private fun connected() = PennyServices.connected(server.url("").toString(), InMemorySessionStore())

    @Test
    fun googleAndPhoneSayTheyAreNotAvailableYet() {
        val services = connected()
        compose.setContent { PennyApp(services) }

        compose.onNodeWithTag("social-google").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists(HttpAuthService.SOCIAL_UNAVAILABLE) }
        compose.onNodeWithTag("social-phone-otp").performClick()
        compose.waitForIdle()
        assertTrue(!compose.onAllNodesWithTagExists("phone-dialog"))
        assertTrue(compose.onAllNodesWithTextExists(HttpAuthService.SOCIAL_UNAVAILABLE))
        assertEquals(AuthState.SignedOut, services.auth.state.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aUsernameLoginGoesToTheServerAndLandsHomeWithTheToken() {
        val services = connected()
        compose.setContent { PennyApp(services) }

        compose.onNodeWithTag("login-id-input").performTextInput("ana")
        compose.waitForIdle()
        compose.onNodeWithTag("login-password-input").performTextInput("penny123")
        compose.waitForIdle()
        compose.onNodeWithTag("login-submit").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("home-page") }
        compose.onNodeWithTag("home-page").assertIsDisplayed()

        assertTrue(services.auth.state.value is AuthState.SignedIn)
        // Home replaces the login screen mid-flow; the prefs must still be saved.
        compose.waitUntil(5_000) { runBlocking { services.prefs.username() } == "ana" }
        runBlocking { assertEquals("Ana Rao", services.prefs.fullName()) }
        // The identifier goes to the server as typed: no client-side lookup first.
        assertEquals("/auth/login", seen.first().path)
        assertTrue(seen.first().getHeader("Authorization") == null)
        compose.waitUntil(5_000) { seen.any { it.path.orEmpty().startsWith("/expenses/ana") } }
        assertTrue(seen.filter { it.path.orEmpty().startsWith("/expenses/") }.all { it.getHeader("Authorization") == "Bearer tok-1" })
    }

    @Test
    fun anAccountWithoutAUsernameIsSentToOnboardingNotHome() {
        val services = connected()
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            PennyApp(services, nav)
        }

        compose.onNodeWithTag("login-id-input").performTextInput("new@penny.app")
        compose.waitForIdle()
        compose.onNodeWithTag("login-password-input").performTextInput("halfway1")
        compose.waitForIdle()
        compose.onNodeWithTag("login-submit").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("onboarding-page") }
        compose.onNodeWithTag("onboarding-page").assertIsDisplayed()
        compose.waitUntil(5_000) {
            nav.currentBackStackEntry?.let {
                it.destination.route == "onboarding" && it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            } == true
        }
        runBlocking { assertEquals(null, services.prefs.username()) }
    }

    @Test
    fun aWrongPasswordStaysOnLoginWithTheInlineError() {
        val services = connected()
        compose.setContent { PennyApp(services) }

        compose.onNodeWithTag("login-id-input").performTextInput("ana@penny.app")
        compose.waitForIdle()
        compose.onNodeWithTag("login-password-input").performTextInput("nope42")
        compose.waitForIdle()
        compose.onNodeWithTag("login-submit").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("Could not sign in", substring = true) }
        assertEquals(AuthState.SignedOut, services.auth.state.value)
        assertEquals(listOf("/auth/login"), seen.map { it.path })
    }
}
