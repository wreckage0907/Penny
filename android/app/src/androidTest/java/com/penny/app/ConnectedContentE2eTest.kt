package com.penny.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.penny.app.core.InMemoryLearnStore
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.LearnState
import com.penny.app.core.LessonKey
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
 * Backend slice B6 on device: the Learn path's lesson titles, a lesson's
 * text and the Boss Quiz's questions all come from the (scripted) Penny API,
 * asked for as the signed-in account. The journey itself (B3) is held in
 * memory here so the path's gates are set without its wire format.
 */
class ConnectedContentE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<String>()
    private val unit = "1_personal_finance"

    private val question =
        """{"question":"Which account pays interest from the API?","options":["A) A locker","B) A savings account","C) A wallet","D) A piggy bank"],"ans":"B","hint":"It is in the name."}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (request.getHeader("Authorization") != "Bearer tok-1") return json(401, """{"detail":"invalid-token"}""")
                seen += path
                return when {
                    path == "/subfolder" ->
                        json(200, """{"title":["1_personal_finance","2_banking_and_accounts","3_credit_and_debt_management"]}""")
                    path == "/get-file/$unit/titles" ->
                        json(200, """{"titles":[${(1..8).joinToString(",") { "\"API lesson $it\"" }}]}""")
                    path == "/get-file/$unit/1_3" ->
                        json(200, """{"content":"# Lesson 3: API lesson 3\n\nServed by the Penny API content route."}""")
                    path.startsWith("/generate_questions/introduction_to_personal_finance") ->
                        json(200, """{"Introduction to Personal Finance":{${(1..10).joinToString(",") { "\"question_$it\":$question" }}}}""")
                    path.startsWith("/onboarding/ana") ->
                        json(200, """{"user":{"firstName":"Ana","lastName":"Rao","email":"ana@penny.app","phone":"","coins":0}}""")
                    path.startsWith("/expenses/ana") || path.startsWith("/income/ana") -> json(200, "{}")
                    path.startsWith("/allocations/ana") -> json(200, """{"allocations":[]}""")
                    path.startsWith("/prof/ana") -> json(200, """{"url":null}""")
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

    private fun boot(journey: LearnState) {
        val session = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))
        val connected = PennyServices.connected(server.url("").toString(), InMemorySessionStore(session))
        val services = PennyServices(
            auth = connected.auth, users = connected.users, prefs = connected.prefs,
            profileImages = connected.profileImages, expenses = connected.expenses,
            meta = connected.meta, allocations = connected.allocations, chat = connected.chat,
            courses = connected.courses, mcq = connected.mcq,
            learn = InMemoryLearnStore(journey),
        )
        compose.setContent { PennyApp(services) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("nav-learn") }
        compose.onNodeWithTag("nav-learn").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("learn-page") }
    }

    @Test
    fun thePathAndALessonComeFromTheApi() {
        boot(LearnState(coins = 50, completed = setOf(LessonKey(unit, 0), LessonKey(unit, 1))))
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("API lesson 3", substring = true) }
        compose.onNodeWithTag("learn-stop-2").performScrollTo()
        compose.onNodeWithTag("stop-action").performScrollTo().performClick() // Start Lesson 3
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("lesson-page") }
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("Served by the Penny API content route.", substring = true) }
        assertTrue(seen.toString(), "/subfolder" in seen)
        assertTrue(seen.toString(), "/get-file/$unit/titles" in seen)
        assertTrue(seen.toString(), "/get-file/$unit/1_3" in seen)
    }

    @Test
    fun theBossQuizAsksTheApisQuestions() {
        boot(LearnState(coins = 240, completed = (0 until 8).map { LessonKey(unit, it) }.toSet()))
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("learn-boss") }
        compose.onNodeWithTag("boss-start").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("quiz-page") }
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("Which account pays interest from the API?") }
        assertTrue(seen.toString(), seen.any { it.startsWith("/generate_questions/introduction_to_personal_finance") })
    }
}
