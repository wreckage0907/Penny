package com.penny.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.penny.app.core.InMemorySessionStore
import com.penny.app.core.StoredSession
import com.penny.app.ui.PennyApp
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Backend slice B5 on device: a photo picked in Edit Profile is shrunk to an
 * avatar JPEG, uploaded to the (scripted) Penny API on Save, and its signed
 * link is what the app then loads to show it.
 */
class ConnectedProfilePictureE2eTest {

    private val compose = createComposeRule()

    /**
     * JUnit rules wrap @Before/@After, so an @After shutdown ran while the
     * compose rule's activity — and the app's in-flight image request — was
     * still alive. MockWebServer then waited on a busy queue ("Gave up waiting
     * for queue to shut down" on PR #37 and PR #38, attempt 1).
     *
     * Ordering fix: this rule is OUTER around the compose rule, so its finally
     * runs only after the inner compose statement has closed the activity.
     * The lateinit guard covers setup failing before the server exists.
     *
     * A shutdown failure is attached as suppressed when the test is already
     * failing, so teardown can never hide the real assertion; when the test
     * passed, the shutdown failure still propagates and stays visible.
     */
    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(object : TestRule {
            override fun apply(base: Statement, description: Description): Statement =
                object : Statement() {
                    override fun evaluate() {
                        var primary: Throwable? = null
                        try {
                            base.evaluate()
                        } catch (failure: Throwable) {
                            primary = failure
                            throw failure
                        } finally {
                            if (::server.isInitialized) {
                                try {
                                    server.shutdown()
                                } catch (shutdownFailure: Throwable) {
                                    val existing = primary
                                    if (existing == null) throw shutdownFailure
                                    existing.addSuppressed(shutdownFailure)
                                }
                            }
                        }
                    }
                }
        })
        .around(compose)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<String>()
    @Volatile private var stored: ByteArray? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seen += "${request.method} $path"
                if (path.startsWith("/img/ana")) {
                    // The signed link: no token, as the image loader sends none.
                    val bytes = stored ?: return json(404, """{"detail":"picture-not-found"}""")
                    return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(bytes))
                }
                if (request.getHeader("Authorization") != "Bearer tok-1") return json(401, """{"detail":"invalid-token"}""")
                val link = server.url("/img/ana?v=${stored?.size ?: 0}&exp=9&sig=s").toString()
                return when {
                    path == "/prof/ana" && request.method == "GET" ->
                        json(200, if (stored == null) """{"url":null}""" else """{"url":"$link"}""")
                    path == "/prof/ana" && request.method == "PUT" -> {
                        stored = request.body.readByteArray()
                        json(200, """{"url":"${server.url("/img/ana?v=${stored!!.size}&exp=9&sig=s")}"}""")
                    }
                    path == "/onboarding/ana" && request.method == "GET" ->
                        json(200, """{"user":{"firstName":"Ana","lastName":"Rao","email":"ana@penny.app","phone":"","coins":0}}""")
                    path == "/onboarding/ana" -> json(200, """{"message":"ok"}""")
                    path.startsWith("/update-custom-claims/") -> json(200, """{"message":"ok"}""")
                    path.startsWith("/expenses/ana") -> json(200, "{}")
                    path.startsWith("/income/ana") -> json(200, "{}")
                    path.startsWith("/allocations/ana") -> json(200, """{"allocations":[]}""")
                    path == "/learn/me" -> json(200, """{"state":null}""")
                    else -> json(404, """{"detail":"Not Found"}""")
                }
            }
        }
        server.start()
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun aPickedPhotoIsShrunkUploadedOnSaveAndShownFromItsLink() {
        // A 2000×1500 "camera photo" the picker hands back.
        val photo = File(context.cacheDir, "camera.png").apply {
            val bitmap = Bitmap.createBitmap(2000, 1500, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        val stored0 = StoredSession("tok-1", "uid-1", "ana@penny.app", mapOf("username" to "ana", "fullName" to "Ana Rao"))
        val connected = PennyServices.connected(
            server.url("").toString(), InMemorySessionStore(stored0), readImage = AvatarImages.reader(context),
        )
        val services = PennyServices(
            auth = connected.auth, users = connected.users, prefs = connected.prefs,
            profileImages = connected.profileImages, expenses = connected.expenses,
            meta = connected.meta, allocations = connected.allocations, learn = connected.learn,
            chat = connected.chat, pickImage = { "file://${photo.path}" },
        )
        compose.setContent { PennyApp(services) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("nav-profile") }
        compose.onNodeWithTag("nav-profile").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("profile-edit") }
        compose.onNodeWithTag("profile-edit").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTextExists("Ana Rao") }

        compose.onNodeWithTag("edit-picture").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("edit-avatar-image") }
        // Staged only: nothing is uploaded before Save.
        assertTrue(seen.none { it.startsWith("PUT /prof") })

        compose.onNodeWithTag("edit-save").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTagExists("profile-saved-banner") }
        val upload = stored!!
        // A JPEG avatar, not the multi-MB original.
        assertEquals(0xFF.toByte(), upload[0]); assertEquals(0xD8.toByte(), upload[1])
        assertTrue("${upload.size} bytes", upload.size < 200_000)
        val avatar = android.graphics.BitmapFactory.decodeByteArray(upload, 0, upload.size)
        assertEquals(AvatarImages.MAX_SIDE, avatar.width)
        assertEquals(480, avatar.height)
        // Profile now loads the picture through its signed link.
        compose.waitUntil(10_000) { seen.any { it.startsWith("GET /img/ana") } }
    }
}
