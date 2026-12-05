package com.penny.app.core

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Backend slice B5: Edit Profile's save reports failures instead of crashing or passing for success. */
class ProfileSaveTest {
    private val auth = FakeAuthService(mapOf(FakeAuthService.DEMO_EMAIL to FakeAuthService.DEMO_PASSWORD), signedInAs = FakeAuthService.DEMO_EMAIL)
    private val directory = runBlocking { FakeUserDirectory.demo(auth) }
    private val prefs = InMemoryUserPrefs()
    private val calls = mutableListOf<String>()

    /** A picture store that answers [answer] (or throws it). */
    private fun images(answer: () -> Boolean) = object : ProfileImages {
        override suspend fun imageUrl(username: String): String? = null
        override suspend fun upload(username: String, localImage: String): Boolean { calls += "upload $username $localImage"; return answer() }
        override suspend fun delete(username: String): Boolean { calls += "delete $username"; return answer() }
    }

    private fun failing(update: suspend () -> Boolean) = object : UserDirectory by directory {
        override suspend fun updateUser(username: String, firstName: String, lastName: String, email: String, phone: String): Boolean {
            calls += "update"
            return update()
        }
    }

    private fun draft(photo: ProfileExtras.PhotoStage = ProfileExtras.PhotoStage.Unchanged) =
        ProfileExtras.ProfileDraft("  Ana Maria Rao ", " ana@penny.app ", " 99 ", photo)

    private fun save(dir: UserDirectory = directory, images: ProfileImages = images { true }, photo: ProfileExtras.PhotoStage = ProfileExtras.PhotoStage.Unchanged) =
        runBlocking { ProfileExtras.save(auth, dir, prefs, images, "demo", draft(photo)) }

    @Test
    fun `a full save updates the profile, the claims' name, the local name and the photo`() {
        assertEquals(ProfileExtras.SaveOutcome.Saved, save(photo = ProfileExtras.PhotoStage.Replaced("content://p/1")))
        val user = runBlocking { directory.getUser("demo") }!!["user"].toString()
        assertTrue(user, user.contains("\"firstName\":\"Ana\"") && user.contains("\"lastName\":\"Maria Rao\"") && user.contains("\"email\":\"ana@penny.app\""))
        assertEquals("Ana Maria Rao", runBlocking { prefs.fullName() })
        assertEquals("Ana Maria Rao", runBlocking { auth.customClaims() }!!["fullName"])
        assertEquals(listOf("upload demo content://p/1"), calls)
    }

    @Test
    fun `removing the photo deletes it, and no photo change touches no picture`() {
        assertEquals(ProfileExtras.SaveOutcome.Saved, save(photo = ProfileExtras.PhotoStage.Removed))
        assertEquals(listOf("delete demo"), calls)
        calls.clear()
        assertEquals(ProfileExtras.SaveOutcome.Saved, save())
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `details the server refused or never got fail the save, and the photo is not attempted`() {
        for (update in listOf<suspend () -> Boolean>({ false }, { throw IOException("offline") })) {
            calls.clear()
            val outcome = save(failing(update), photo = ProfileExtras.PhotoStage.Replaced("content://p/1"))
            assertEquals(ProfileExtras.SaveOutcome.Failed(ProfileExtras.DETAILS_NOT_SAVED), outcome)
            assertEquals(listOf("update"), calls)
        }
        assertEquals(null, runBlocking { prefs.fullName() })
    }

    @Test
    fun `a photo the server refused or never got fails the save after the details are saved`() {
        for (answer in listOf<() -> Boolean>({ false }, { throw IOException("offline") })) {
            for (photo in listOf(ProfileExtras.PhotoStage.Replaced("content://p/1"), ProfileExtras.PhotoStage.Removed)) {
                assertEquals(ProfileExtras.SaveOutcome.Failed(ProfileExtras.PHOTO_NOT_SAVED), save(images = images(answer), photo = photo))
            }
        }
        assertEquals("Ana Maria Rao", runBlocking { prefs.fullName() })
    }

    @Test
    fun `a failed claims update does not fail the save (best effort, as before)`() {
        val claimsDown = object : UserDirectory by directory {
            override suspend fun updateCustomClaims(uid: String, username: String, fullName: String): Boolean = throw IOException("offline")
        }
        assertEquals(ProfileExtras.SaveOutcome.Saved, save(claimsDown))
    }

    @Test
    fun `cancellation is never swallowed`() {
        assertThrows(CancellationException::class.java) { save(failing { throw CancellationException("left") }) }
        assertThrows(CancellationException::class.java) {
            save(images = images { throw CancellationException("left") }, photo = ProfileExtras.PhotoStage.Removed)
        }
    }
}
