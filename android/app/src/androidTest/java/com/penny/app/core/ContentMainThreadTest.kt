package com.penny.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Backend slice B6: the Learn and quiz screens call [HttpCourseContent] and
 * [McqService] straight from Compose (main dispatcher). A body still arriving
 * must not be read there (NetworkOnMainThreadException, as
 * [ExpenseServiceMainThreadTest] found for B1); McqService read it on the
 * caller's thread until B6 (LEDGER B1 note).
 */
class ContentMainThreadTest {
    private lateinit var server: MockWebServer
    private val base get() = server.url("").toString().trimEnd('/')

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun slow(body: String) =
        server.enqueue(MockResponse().setBody(body).throttleBody(16, 50, TimeUnit.MILLISECONDS))

    @Test
    fun questionsAreMainSafeWhenTheBodyArrivesSlowly() = runBlocking<Unit> {
        val q = """{"question":"What is the main goal of a budget?","options":["A) a","B) b","C) c","D) d"],"ans":"B","hint":"h"}"""
        slow("""{"Introduction to Personal Finance":{"question_1":$q,"question_2":$q}}""")
        // Built off Main: MockWebServer.url() resolves its host name (a
        // lookup StrictMode flags on a cold emulator); only the fetch is under test.
        val service = McqService(base, token = { "tok" })
        val chapter = withContext(Dispatchers.Main) { service.fetchQuestions("introduction_to_personal_finance") }
        assertEquals(2, chapter.questions.size)
    }

    @Test
    fun lessonsAreMainSafeWhenTheBodyArrivesSlowly() = runBlocking<Unit> {
        val lesson = "# Lesson 1: How banks work\n\n" + "Banks keep your money safe. ".repeat(20)
        slow(buildJsonObject { put("content", JsonPrimitive(lesson)) }.toString())
        slow("""{"title":["1_personal_finance","2_banking_and_accounts","3_credit_and_debt_management"]}""")
        val courses = HttpCourseContent(base, { "tok" })
        val content = withContext(Dispatchers.Main) { courses.file("2_banking_and_accounts", "2_1") }
        assertEquals(lesson, CourseFlows.lessonContent(content))
        // subfolders() swallows every failure, so a main-thread read would
        // show up as an empty list, not a crash.
        val units = withContext(Dispatchers.Main) { CourseFlows.modules(courses.subfolders()) }
        assertEquals(3, units.size)
    }
}
