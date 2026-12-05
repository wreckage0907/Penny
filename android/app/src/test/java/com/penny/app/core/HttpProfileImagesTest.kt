package com.penny.app.core

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Backend slice B5: [HttpProfileImages] on /prof/{username} (backend/penny_api/pictures.py). */
class HttpProfileImagesTest {
    private lateinit var server: MockWebServer
    private val read = mutableListOf<String>()
    private val avatar = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun images(token: String? = "tok-1", readImage: suspend (String) -> ByteArray = { read += it; avatar }) =
        HttpProfileImages(server.url("").toString().trimEnd('/'), { token }, readImage)

    private fun reply(code: Int, body: String = "{}") = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test
    fun `the picture link is fetched with the token, and none is null`() = runBlocking<Unit> {
        reply(200, """{"url":"http://10.0.2.2:8000/prof/ana/image?v=ab&exp=1&sig=cd"}""")
        assertEquals("http://10.0.2.2:8000/prof/ana/image?v=ab&exp=1&sig=cd", images().imageUrl("ana"))
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET /prof/ana", "${request.method} ${request.path}")
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        reply(200, """{"url":null}""")
        assertNull(images().imageUrl("ana"))
    }

    @Test
    fun `an unknown username asks nothing and has no picture`() = runBlocking<Unit> {
        for (name in listOf("", ".", "..", "a/b", "a b", "x".repeat(41))) assertNull(name, images().imageUrl(name))
        for (name in listOf("", "..", "a/b")) {
            assertFalse(images().upload(name, "/tmp/x"))
            assertFalse(images().delete(name))
        }
        assertEquals(0, server.requestCount)
        assertTrue(read.isEmpty())
    }

    @Test
    fun `a link the screens can't use throws, so they show initials`() {
        val bad = listOf(401 to """{"detail":"invalid-token"}""", 403 to """{"detail":"forbidden"}""", 500 to "",
            200 to "not json", 200 to "[]", 200 to """{"url":7}""", 200 to """{"url":"javascript:alert(1)"}""", 200 to """{"url":{}}""")
        for ((code, body) in bad) {
            reply(code, body)
            assertThrows("$code $body", ProfileImageException::class.java) { runBlocking { images().imageUrl("ana") } }
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertThrows(IOException::class.java) { runBlocking { images().imageUrl("ana") } }
    }

    @Test
    fun `upload sends the read image as the body and answers whether the server took it`() = runBlocking<Unit> {
        reply(200, """{"url":"http://h/prof/ana/image?v=1&exp=2&sig=3"}""")
        assertTrue(images().upload("ana", "content://media/picker/7"))
        assertEquals(listOf("content://media/picker/7"), read)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT /prof/ana", "${request.method} ${request.path}")
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        assertEquals("application/octet-stream", request.getHeader("Content-Type"))
        assertArrayEquals(avatar, request.body.readByteArray())
        for (code in listOf(413, 415, 403)) {
            reply(code, """{"detail":"no"}""")
            assertFalse(images().upload("ana", "content://media/picker/7"))
        }
    }

    @Test
    fun `an image that can't be read, or a dropped connection, throws`() {
        assertThrows(IOException::class.java) {
            runBlocking { images(readImage = { throw IOException("gone") }).upload("ana", "content://x") }
        }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertThrows(IOException::class.java) { runBlocking { images().upload("ana", "content://x") } }
    }

    @Test
    fun `delete answers whether the server said 200 (no picture is still 200)`() = runBlocking<Unit> {
        reply(200, """{"message":"No profile picture found"}""")
        assertTrue(images().delete("ana"))
        assertEquals("DELETE /prof/ana", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.path}" })
        reply(403, """{"detail":"forbidden"}""")
        assertFalse(images().delete("ana"))
    }

    @Test
    fun `the default reader reads a file path or file uri`() = runBlocking<Unit> {
        val file = File.createTempFile("avatar", ".jpg").apply { writeBytes(avatar); deleteOnExit() }
        assertArrayEquals(avatar, HttpProfileImages.readFile(file.path))
        assertArrayEquals(avatar, HttpProfileImages.readFile("file://${file.path}"))
    }
}
