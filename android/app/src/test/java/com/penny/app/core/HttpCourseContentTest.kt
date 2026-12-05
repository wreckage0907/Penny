package com.penny.app.core

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/** Backend slice B6: [HttpCourseContent] on the Penny API's legacy content routes (backend/penny_api/content.py). */
class HttpCourseContentTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun courses(token: String? = "tok-1") = HttpCourseContent(server.url("/").toString(), { token })
    private fun reply(code: Int, body: String) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun taken() = server.takeRequest(1, TimeUnit.SECONDS)!!

    @Test
    fun `units come from GET subfolder with the token, sorted by the Flutter rule`() = runBlocking<Unit> {
        reply(200, """{"title":["2_banking_and_accounts","1_personal_finance","3_credit_and_debt_management"]}""")
        val units = CourseFlows.modules(courses().subfolders())
        assertEquals(listOf("1_personal_finance", "2_banking_and_accounts", "3_credit_and_debt_management"), units)
        val request = taken()
        assertEquals("GET /subfolder", "${request.method} ${request.path}")
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
    }

    @Test
    fun `signed out, no token is sent`() = runBlocking<Unit> {
        reply(401, """{"detail":"invalid-token"}""")
        courses(token = null).subfolders()
        assertNull(taken().getHeader("Authorization"))
    }

    @Test
    fun `any unit list failure is an empty list, never a throw (the screens call it unguarded)`() = runBlocking<Unit> {
        for ((code, body) in listOf(401 to """{"detail":"invalid-token"}""", 500 to "", 200 to "not json", 200 to "[]")) {
            reply(code, body)
            assertEquals("$code $body", emptyList<String>(), CourseFlows.modules(courses().subfolders()))
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(emptyList<String>(), CourseFlows.modules(courses().subfolders()))
    }

    @Test
    fun `a lesson is its markdown, fetched by unit and file`() = runBlocking<Unit> {
        reply(200, """{"content":"# Lesson 3: Fixed deposits\n\nLock it in."}""")
        val text = CourseFlows.lessonContent(courses().file("2_banking_and_accounts", "2_3"))
        assertEquals("# Lesson 3: Fixed deposits\n\nLock it in.", text)
        assertEquals("/get-file/2_banking_and_accounts/2_3", taken().path)
    }

    @Test
    fun `lesson titles for the Learn path come from the titles file`() = runBlocking<Unit> {
        reply(200, """{"titles":["How banks work","Savings accounts"]}""")
        assertEquals(listOf("How banks work", "Savings accounts"), courses().lessonTitles("2_banking_and_accounts"))
        assertEquals("/get-file/2_banking_and_accounts/titles", taken().path)
        reply(404, """{"detail":"File not found"}""")
        assertEquals(emptyList<String>(), courses().lessonTitles("9_nothing"))
    }

    @Test
    fun `a lesson that can't be had throws, so the page shows Failed to load content`() {
        val bad = listOf(404 to """{"detail":"File not found"}""", 401 to """{"detail":"invalid-token"}""",
            500 to "", 200 to "not json", 200 to "[]")
        for ((code, body) in bad) {
            reply(code, body)
            assertThrows("$code $body", CourseContentException::class.java) {
                runBlocking { courses().file("1_personal_finance", "1_1") }
            }
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertThrows(CourseContentException::class.java) { runBlocking { courses().file("1_personal_finance", "1_1") } }
    }

    @Test
    fun `a name that is not one plain segment is never asked for`() {
        for ((unit, file) in listOf("" to "1_1", "1_personal_finance" to "", ".." to "1_1", "1_personal_finance" to "../x",
            "a/b" to "1_1", "1_personal_finance" to "1_1.md", "1_personal_finance" to "a b", "x".repeat(81) to "1_1")) {
            assertThrows("$unit/$file", CourseContentException::class.java) { runBlocking { courses().file(unit, file) } }
        }
        assertEquals(0, server.requestCount)
    }
}
