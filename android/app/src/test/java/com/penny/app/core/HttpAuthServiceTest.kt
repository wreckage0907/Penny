package com.penny.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

/** Backend slice B2: [HttpAuthService] against the Penny API's /auth contract. */
class HttpAuthServiceTest {
    private lateinit var server: MockWebServer
    private lateinit var store: InMemorySessionStore
    private val ana = StoredSession("tok-1", "uid-1", "Ana@Penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = InMemorySessionStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun service() = HttpAuthService(server.url("").toString().trimEnd('/'), store)
    /** Nothing listens on port 1: a deterministic transport failure. */
    private fun offline() = HttpAuthService("http://127.0.0.1:1", store)
    private fun reply(code: Int, body: String) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun sessionJson(token: String = "tok-1", claims: String = """{"username":"ana","fullName":"Ana Rao"}""") =
        """{"uid":"uid-1","email":"Ana@Penny.app","token":"$token","claims":$claims}"""
    private fun body(): Map<String, String> =
        Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun `starts signed out without a stored session, signed in (offline) with one`() {
        assertEquals(AuthState.SignedOut, service().state.value)
        store.write(ana)
        val auth = service()
        assertEquals(AuthState.SignedIn(PennyUser("uid-1", "Ana@Penny.app")), auth.state.value)
        assertEquals("tok-1", auth.token())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `signUp posts credentials, signs in and stores the session`() = runBlocking<Unit> {
        reply(200, sessionJson(claims = "{}"))
        val auth = service()
        assertEquals(PennyUser("uid-1", "Ana@Penny.app"), auth.signUp("Ana@Penny.app", "penny123"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/auth/signup", req.path)
        assertNull(req.getHeader("Authorization"))
        assertEquals(mapOf("email" to "Ana@Penny.app", "password" to "penny123"),
            Json.parseToJsonElement(req.body.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertTrue(auth.state.value is AuthState.SignedIn)
        assertEquals(StoredSession("tok-1", "uid-1", "Ana@Penny.app"), store.read())
    }

    @Test
    fun `signUp and login return null on any failure, like auth dart`() = runBlocking<Unit> {
        val auth = service()
        reply(409, """{"detail":"email-already-in-use"}""")
        assertNull(auth.signUp("ana@penny.app", "penny123"))
        reply(401, """{"detail":"invalid-credential"}""")
        assertNull(auth.login("ana@penny.app", "nope"))
        assertNull(offline().loginWithIdentifier("ana", "penny123"))
        reply(200, "not json")
        assertNull(auth.loginWithIdentifier("ana", "penny123"))
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(store.read())
    }

    @Test
    fun `login sends the identifier as typed and keeps the claims`() = runBlocking<Unit> {
        reply(200, sessionJson())
        val auth = service()
        assertEquals(PennyUser("uid-1", "Ana@Penny.app"), auth.loginWithIdentifier("ana", "penny123"))
        assertEquals(mapOf("identifier" to "ana", "password" to "penny123"), body())
        assertEquals(ana, store.read())
    }

    @Test
    fun `signOut forgets the session locally`() = runBlocking<Unit> {
        store.write(ana)
        val auth = service()
        auth.signOut()
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(store.read())
        assertNull(auth.token())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `customClaims re-reads auth me and remembers the answer`() = runBlocking<Unit> {
        store.write(ana.copy(claims = emptyMap()))
        reply(200, """{"uid":"uid-1","email":"Ana@Penny.app","claims":{"username":"ana"}}""")
        val auth = service()
        assertEquals(mapOf("username" to "ana"), auth.customClaims())
        val req = server.takeRequest()
        assertEquals("/auth/me", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        assertEquals(mapOf("username" to "ana"), store.read()!!.claims)
    }

    @Test
    fun `customClaims signs out on a revoked or expired token`() = runBlocking<Unit> {
        store.write(ana)
        reply(401, """{"detail":"invalid-token"}""")
        val auth = service()
        assertNull(auth.customClaims())
        assertEquals(AuthState.SignedOut, auth.state.value)
        assertNull(store.read())
    }

    @Test
    fun `a late 401 for an old token does not sign out the newer session`() = runBlocking<Unit> {
        store.write(ana)
        val auth = service()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"invalid-token"}""")
            .setHeadersDelay(500, java.util.concurrent.TimeUnit.MILLISECONDS))
        reply(200, sessionJson(token = "tok-2"))
        val stale = async(Dispatchers.IO) { auth.customClaims() }
        while (server.requestCount < 1) Thread.yield()
        assertEquals(PennyUser("uid-1", "Ana@Penny.app"), auth.loginWithIdentifier("ana", "penny123"))
        assertNull(stale.await())
        assertEquals("tok-2", auth.token())
        assertEquals("tok-2", store.read()!!.token)
        assertTrue(auth.state.value is AuthState.SignedIn)
    }

    @Test
    fun `customClaims offline or on a server error answers from memory`() = runBlocking<Unit> {
        store.write(ana)
        assertEquals(ana.claims, offline().customClaims())
        val auth = service()
        reply(503, "down")
        assertEquals(ana.claims, auth.customClaims())
        reply(200, "garbage")
        assertEquals(ana.claims, auth.customClaims())
        assertTrue(auth.state.value is AuthState.SignedIn)
        assertNull(service().also { it.signOut() }.customClaims())
    }

    @Test
    fun `social sign-in is unavailable and says so`() = runBlocking<Unit> {
        val auth = service()
        assertFalse(auth.supportsSocialSignIn)
        assertEquals(SocialSignIn(null, error = HttpAuthService.SOCIAL_UNAVAILABLE), auth.signInWithProvider(SocialProvider.GOOGLE))
        assertFalse(auth.verifyPhoneNumber("+91 98765 43210"))
        assertFalse(auth.signInWithSmsCode("123456"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `changePassword stores the new token and maps failures to the Firebase texts`() = runBlocking<Unit> {
        store.write(ana)
        val auth = service()
        reply(200, """{"token":"tok-2"}""")
        auth.changePassword("penny123", "newpass1")
        assertEquals(mapOf("current_password" to "penny123", "new_password" to "newpass1"), body())
        assertEquals("tok-2", store.read()!!.token)

        reply(401, """{"detail":"invalid-credential"}""")
        assertEquals(FakeAuthService.INVALID_CREDENTIAL,
            assertThrows(AuthFailure::class.java) { runBlocking { auth.changePassword("x", "newpass1") } }.dartText)
        reply(400, """{"detail":"weak-password"}""")
        assertEquals(FakeAuthService.WEAK_PASSWORD,
            assertThrows(AuthFailure::class.java) { runBlocking { auth.changePassword("newpass1", "1") } }.dartText)
        assertEquals(HttpAuthService.NETWORK_FAILED,
            assertThrows(AuthFailure::class.java) { runBlocking { offline().changePassword("a", "b") } }.dartText)
        reply(200, "{}")
        assertThrows(AuthFailure::class.java) { runBlocking { auth.changePassword("newpass1", "newpass2") } }
        assertEquals("tok-2", store.read()!!.token)
    }

    @Test
    fun `changePassword when signed out throws the app's text without a request`() {
        val e = assertThrows(AuthFailure::class.java) { runBlocking { service().changePassword("a", "bbbbbb") } }
        assertEquals("Exception: No user currently signed in", e.dartText)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `deleteCurrentUser deletes the account and signs out, also on an already-dead token`() = runBlocking<Unit> {
        store.write(ana)
        reply(200, """{"message":"Account deleted."}""")
        val auth = service()
        auth.deleteCurrentUser()
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/auth/me", req.path)
        assertEquals(AuthState.SignedOut, auth.state.value)

        store.write(ana)
        reply(401, """{"detail":"invalid-token"}""")
        val again = service()
        again.deleteCurrentUser()
        assertEquals(AuthState.SignedOut, again.state.value)
    }

    @Test
    fun `deleteCurrentUser without a recent login says so in Firebase's words`() = runBlocking<Unit> {
        store.write(ana)
        reply(403, """{"detail":"requires-recent-login"}""")
        val auth = service()
        val e = assertThrows(AuthFailure::class.java) { runBlocking { auth.deleteCurrentUser() } }
        assertEquals(HttpAuthService.REQUIRES_RECENT_LOGIN, e.dartText)
        assertTrue(auth.state.value is AuthState.SignedIn)
    }

    @Test
    fun `deleteCurrentUser keeps the session when the server fails`() = runBlocking<Unit> {
        store.write(ana)
        reply(500, "boom")
        val auth = service()
        assertThrows(AuthFailure::class.java) { runBlocking { auth.deleteCurrentUser() } }
        assertTrue(auth.state.value is AuthState.SignedIn)
    }

    @Test
    fun `password reset maps the server results and signs out on success`() = runBlocking<Unit> {
        store.write(ana)
        val auth = service()
        reply(200, """{"sent":true}""")
        assertTrue(auth.requestPasswordReset("ana@penny.app"))
        assertEquals(mapOf("email" to "ana@penny.app"), body())
        reply(200, """{"sent":false}""")
        assertFalse(auth.requestPasswordReset("nobody@penny.app"))
        server.takeRequest()
        for ((wire, result) in listOf(
            "invalid-code" to ResetResult.InvalidCode,
            "expired-code" to ResetResult.ExpiredCode,
            "weak-password" to ResetResult.WeakPassword,
        )) {
            reply(200, """{"result":"$wire"}""")
            assertEquals(result, auth.completePasswordReset("ana@penny.app", "123456", "x"))
            server.takeRequest()
            assertTrue(auth.state.value is AuthState.SignedIn)
        }
        reply(200, """{"result":"success"}""")
        assertEquals(ResetResult.Success, auth.completePasswordReset("ana@penny.app", "123456", "newpass1"))
        assertEquals(mapOf("email" to "ana@penny.app", "code" to "123456", "new_password" to "newpass1"), body())
        assertEquals(AuthState.SignedOut, auth.state.value)
    }

    @Test
    fun `password reset transport failures throw for the screen to report`() {
        assertThrows(java.io.IOException::class.java) { runBlocking { offline().requestPasswordReset("a@b.co") } }
        val auth = service()
        reply(500, "boom")
        assertThrows(java.io.IOException::class.java) { runBlocking { auth.completePasswordReset("a@b.co", "1", "x") } }
    }

    @Test
    fun `reauthenticate checks the password for the signed-in account only`() = runBlocking<Unit> {
        store.write(ana)
        val auth = service()
        reply(200, """{"ok":true,"token":"tok-fresh"}""")
        assertTrue(auth.reauthenticate("ana@penny.app", "penny123"))
        // The fresh token replaces the session's: deletion needs a recent login.
        assertEquals("tok-fresh", auth.token())
        assertEquals("tok-fresh", store.read()!!.token)
        val req = server.takeRequest()
        assertEquals("/auth/reauthenticate", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        reply(401, """{"detail":"invalid-credential"}""")
        assertFalse(auth.reauthenticate("ana@penny.app", "nope"))
        assertEquals("tok-fresh", auth.token())
        server.takeRequest()
        assertFalse(auth.reauthenticate("someone@else.com", "penny123"))
        assertEquals(2, server.requestCount)
        // Unreachable is not a wrong password: the caller reports it as such.
        assertThrows(java.io.IOException::class.java) {
            runBlocking { offline().reauthenticate("ana@penny.app", "penny123") }
        }
    }
}
