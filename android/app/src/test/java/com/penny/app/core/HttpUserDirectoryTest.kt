package com.penny.app.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Backend slice B2: [HttpUserDirectory] on /onboarding, /usernames and the claims endpoints. */
class HttpUserDirectoryTest {
    private lateinit var server: MockWebServer
    private var token: String? = "tok-1"
    private val doc = """{"user":{"firstName":"Ana","lastName":"Rao","email":"ana@penny.app","phone":"","coins":0}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun directory() = HttpUserDirectory(server.url("").toString().trimEnd('/'), { token })
    private fun reply(code: Int, body: String = "{}") = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun `getUser returns the owner's document with the bearer token`() = runBlocking<Unit> {
        reply(200, doc)
        assertEquals(Json.parseToJsonElement(doc), directory().getUser("ana"))
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/onboarding/ana", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
    }

    @Test
    fun `getUser is null for a missing or someone else's profile, and never asks for impossible names`() = runBlocking<Unit> {
        reply(404, """{"detail":"User not found"}""")
        assertNull(directory().getUser("ana"))
        reply(403, """{"detail":"forbidden"}""")
        assertNull(directory().getUser("bob"))
        assertNull(directory().getUser(""))
        assertNull(directory().getUser("a/b"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `availability uses the public usernames endpoint`() = runBlocking<Unit> {
        token = null
        reply(200, """{"available":true}""")
        assertTrue(directory().isUsernameAvailable("ana"))
        val req = server.takeRequest()
        assertEquals("/usernames/ana", req.path)
        assertNull(req.getHeader("Authorization"))
        reply(200, """{"available":false}""")
        assertFalse(directory().isUsernameAvailable("ana"))
        assertFalse(directory().isUsernameAvailable("a/b"))
        // The server's rule: refused locally, never "available".
        for (bad in listOf("has space", "a@b", "ä", "x".repeat(41), ".", "..", "")) {
            assertFalse(bad, directory().isValidUsername(bad))
            assertFalse(bad, directory().isUsernameAvailable(bad))
        }
        assertTrue(directory().isValidUsername("ana_rao.1-x"))
        assertEquals(2, server.requestCount)
        reply(500, "boom")
        assertThrows(OnboardingException::class.java) { runBlocking { directory().isUsernameAvailable("x") } }
    }

    @Test
    fun `createUser posts the legacy snake_case profile and surfaces failures in the Dart text`() = runBlocking<Unit> {
        reply(200, doc)
        directory().createUser("ana", NewUser("ana", "Ana", "Rao", "ana@penny.app", "+91 1"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/onboarding/ana", req.path)
        assertEquals(
            mapOf("first_name" to "Ana", "last_name" to "Rao", "email" to "ana@penny.app", "phone" to "+91 1"),
            json(req.body.readUtf8()),
        )
        reply(409, """{"detail":"username-taken"}""")
        val e = assertThrows(OnboardingException::class.java) {
            runBlocking { directory().createUser("ana", NewUser("ana", "A", "R", "e", "")) }
        }
        assertEquals("Exception: Failed to post user data: {\"detail\":\"username-taken\"}", e.message)
    }

    @Test
    fun `claims calls target the uid with camelCase fullName`() = runBlocking<Unit> {
        reply(200, """{"success":true}""")
        directory().setCustomClaims("uid-1", "ana", "Ana Rao")
        val set = server.takeRequest()
        assertEquals("/set-custom-claims", set.path)
        assertEquals(mapOf("uid" to "uid-1", "username" to "ana", "fullName" to "Ana Rao"), json(set.body.readUtf8()))

        reply(200, """{"success":true}""")
        assertTrue(directory().updateCustomClaims("uid-1", "ana", "Ana R"))
        val update = server.takeRequest()
        assertEquals("PUT", update.method)
        assertEquals("/update-custom-claims/uid-1", update.path)

        reply(500)
        directory().deleteCustomClaims("uid-1") // response ignored, like the app
        assertEquals("/delete-custom-claims/uid-1", server.takeRequest().path)

        reply(409, """{"detail":"username-mismatch"}""")
        assertThrows(OnboardingException::class.java) { runBlocking { directory().setCustomClaims("uid-1", "x", "y") } }
    }

    @Test
    fun `update and delete report success as a boolean`() = runBlocking<Unit> {
        reply(200)
        assertTrue(directory().updateUser("ana", "Ana", "Rao", "e", "p"))
        assertEquals("PUT", server.takeRequest().method)
        reply(404)
        assertFalse(directory().updateUser("ana", "Ana", "Rao", "e", "p"))
        server.takeRequest()
        reply(200)
        assertTrue(directory().deleteUser("ana"))
        assertEquals("DELETE", server.takeRequest().method)
        reply(403)
        assertFalse(directory().deleteUser("bob"))
    }

    @Test
    fun `deleteUser never sends a name that can't be a username`() = runBlocking<Unit> {
        // DELETE /onboarding/ would 404, which counts as "already deleted".
        for (bad in listOf("", ".", "..", "a/b")) assertFalse(bad, directory().deleteUser(bad))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a retried account deletion gets past a profile an earlier attempt already removed`() = runBlocking<Unit> {
        reply(404, """{"detail":"User not found"}""")
        assertTrue(directory().deleteUser("ana"))
        // Claims removal can't abort the flow either: DELETE /auth/me follows.
        HttpUserDirectory("http://127.0.0.1:1", { token }).deleteCustomClaims("uid-1")
    }

    @Test
    fun `usernameForEmail is not offered, the server resolves emails at login`() = runBlocking<Unit> {
        assertNull(directory().usernameForEmail("ana@penny.app"))
        assertEquals(0, server.requestCount)
    }
}
