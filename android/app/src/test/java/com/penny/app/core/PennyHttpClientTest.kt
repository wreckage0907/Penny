package com.penny.app.core

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Backend slice B2, found live: with retries off, a pooled connection the
 * server had already closed (uvicorn keep-alive: 5 s) failed the first
 * sign-in after a pause without reaching the server. The Penny client
 * drops idle connections before the server does.
 */
class PennyHttpClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun get(client: OkHttpClient) = runBlocking {
        server.enqueue(MockResponse().setBody("ok"))
        client.send(Request.Builder().url(server.url("/")).build())
        server.takeRequest().sequenceNumber // 0 = first request on a fresh connection
    }

    @Test
    fun `idle connections outlive neither the keep-alive nor uvicorn's 5 s`() {
        assertTrue(PENNY_KEEP_ALIVE_MS < 5_000)
        val client = pennyHttpClient(keepAliveMs = 150)
        assertEquals(0, get(client))
        assertEquals(1, get(client)) // back-to-back calls still share a connection
        Thread.sleep(400)
        assertEquals(0, get(client)) // idle past the keep-alive: a new connection
    }

    @Test
    fun `control - OkHttp's default would reuse the idle connection`() {
        val client = OkHttpClient()
        assertEquals(0, get(client))
        Thread.sleep(400)
        assertEquals(1, get(client))
    }

    @Test
    fun `retries stay off for Dart parity`() {
        assertFalse(pennyHttpClient().retryOnConnectionFailure)
    }
}
