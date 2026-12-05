package com.penny.app.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Backend slice B2: the login button's [AuthFlows.signIn] — the v1 lookup
 * path for the fakes, the server-side path for a [ServerSideLogin] auth.
 */
class AuthFlowsSignInTest {

    /** A server-side-login auth: the identifier goes to the "server" as is. */
    private class ServerAuth(
        private val claims: Map<String, String>?,
        private val accepts: (String, String) -> Boolean,
    ) : AuthService by FakeAuthService(), ServerSideLogin {
        val identifiers = mutableListOf<String>()
        var signedIn = false
        override suspend fun loginWithIdentifier(identifier: String, password: String): PennyUser? {
            identifiers += identifier
            return if (accepts(identifier, password)) PennyUser("uid-1", "ana@penny.app").also { signedIn = true } else null
        }
        override suspend fun customClaims(): Map<String, String>? = if (signedIn) claims else null
    }

    private val directory = runBlocking { FakeUserDirectory.demo(FakeAuthService.demo()) }

    @Test
    fun `fakes keep the v1 path - username or email via the directory`() = runBlocking {
        for (input in listOf("demo", " ${FakeAuthService.DEMO_EMAIL} ")) {
            val auth = FakeAuthService.demo()
            val dir = FakeUserDirectory.demo(auth)
            val prefs = InMemoryUserPrefs()
            assertEquals(input, AuthNext.HOME, AuthFlows.signIn(input, "penny123", dir, auth, prefs))
            assertEquals("demo", prefs.username())
        }
        val auth = FakeAuthService.demo()
        assertEquals(AuthNext.NOTHING, AuthFlows.signIn("nobody", "penny123", FakeUserDirectory.demo(auth), auth, InMemoryUserPrefs()))
    }

    @Test
    fun `server path signs in with the trimmed identifier and saves the claimed username`() = runBlocking {
        val auth = ServerAuth(mapOf("username" to "ana", "fullName" to "Ana Rao")) { _, p -> p == "penny123" }
        val prefs = InMemoryUserPrefs()
        assertEquals(AuthNext.HOME, AuthFlows.signIn("  Ana@Penny.app ", "penny123", directory, auth, prefs))
        assertEquals(listOf("Ana@Penny.app"), auth.identifiers)
        assertEquals("ana", prefs.username())
        assertEquals("Ana Rao", prefs.fullName())
    }

    @Test
    fun `server path sends an account without a username to onboarding`() = runBlocking {
        val auth = ServerAuth(emptyMap()) { _, _ -> true }
        val prefs = InMemoryUserPrefs()
        assertEquals(AuthNext.ONBOARDING, AuthFlows.signIn("ana@penny.app", "penny123", directory, auth, prefs))
        assertNull(prefs.username())
    }

    @Test
    fun `server path failures and blank input are silent`() = runBlocking {
        val auth = ServerAuth(mapOf("username" to "ana")) { _, _ -> false }
        val prefs = InMemoryUserPrefs()
        assertEquals(AuthNext.NOTHING, AuthFlows.signIn("ana", "nope", directory, auth, prefs))
        assertEquals(AuthNext.NOTHING, AuthFlows.signIn("   ", "penny123", directory, auth, prefs))
        assertEquals(listOf("ana"), auth.identifiers)
        assertNull(prefs.username())
    }

    @Test
    fun `server path drops a previous account's prefs, even ones the new claims lack`() = runBlocking {
        val auth = ServerAuth(mapOf("username" to "ana")) { _, _ -> true }
        val prefs = InMemoryUserPrefs()
        prefs.saveUsername("old")
        prefs.saveFullName("Old Name")
        assertEquals(AuthNext.HOME, AuthFlows.signIn("ana", "penny123", directory, auth, prefs))
        assertEquals("ana", prefs.username())
        assertNull(prefs.fullName())
    }

    @Test
    fun `sign-up treats an availability check that throws as a failure, not a crash`() = runBlocking {
        val auth = FakeAuthService.demo()
        val demoDirectory = FakeUserDirectory.demo(auth)
        val offline = object : UserDirectory by demoDirectory {
            override suspend fun isUsernameAvailable(username: String): Boolean =
                throw java.io.IOException("offline")
        }
        val result = AuthFlows.signUpWithProfile("Ana Rao", "ana", "ana@penny.app", "penny123", offline, auth)
        assertEquals(AuthFlows.SignUpResult.Failed, result)
        assertNull(auth.uidOf("ana@penny.app")) // no account created
    }

    @Test
    fun `sign-up refuses a username the directory could never accept, before any account`() = runBlocking {
        val auth = FakeAuthService.demo()
        val demoDirectory = FakeUserDirectory.demo(auth)
        var asked = false
        val strict = object : UserDirectory by demoDirectory {
            override fun isValidUsername(username: String) = ' ' !in username
            override suspend fun isUsernameAvailable(username: String): Boolean { asked = true; return true }
        }
        val result = AuthFlows.signUpWithProfile("Ana Rao", "ana rao", "ana@penny.app", "penny123", strict, auth)
        assertEquals(AuthFlows.SignUpResult.InvalidUsername, result)
        assertEquals(false, asked)
        assertNull(auth.uidOf("ana@penny.app"))
    }

    @Test
    fun `onboarding refuses a username the directory could never accept, without asking it`() = runBlocking {
        val auth = FakeAuthService.demo()
        val demoDirectory = FakeUserDirectory.demo(auth)
        var created = false
        val strict = object : UserDirectory by demoDirectory {
            override fun isValidUsername(username: String) = username != ".."
            override suspend fun createUser(username: String, profile: NewUser): kotlinx.serialization.json.JsonObject {
                created = true
                return demoDirectory.createUser(username, profile)
            }
        }
        val result = AuthFlows.submitOnboarding(NewUser("..", "A", "R", "a@r.io", ""), strict, auth)
        assertEquals(AuthFlows.OnboardingResult.Error("An error occurred: Exception: ${AuthFlows.USERNAME_RULE}"), result)
        assertEquals(false, created)
    }

    @Test
    fun `sign-up asks the directory for availability before creating the account`() = runBlocking {
        val auth = FakeAuthService.demo()
        var asked: String? = null
        val demoDirectory = FakeUserDirectory.demo(auth)
        val taken = object : UserDirectory by demoDirectory {
            override suspend fun isUsernameAvailable(username: String): Boolean { asked = username; return false }
        }
        val result = AuthFlows.signUpWithProfile("Ana Rao", "ana", "ana@penny.app", "penny123", taken, auth)
        assertEquals(AuthFlows.SignUpResult.UsernameTaken, result)
        assertEquals("ana", asked)
        assertNull(auth.uidOf("ana@penny.app")) // no account stranded
        assertTrue(auth.state.value is AuthState.SignedOut)
    }
}
