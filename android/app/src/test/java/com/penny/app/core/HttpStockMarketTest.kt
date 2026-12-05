package com.penny.app.core

import java.time.ZoneId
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

/** Backend slice B7: [HttpStockMarket] on the Penny API's /stocks (backend/penny_api/stocks.py). */
class HttpStockMarketTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun market(token: String? = "tok-1") = HttpStockMarket(server.url("/").toString(), { token })
    private fun reply(code: Int, body: String) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun taken() = server.takeRequest(1, TimeUnit.SECONDS)!!

    /** What the server sends: the legacy yfinance shape, prices always floats. */
    private val bars = """{"2026-12-04 09:30:00":{"Open":348.0,"High":348.36,"Low":348.0,"Close":348.36,"Volume":1200,"Dividends":0.0,"Stock Splits":0.0},""" +
        """"2026-12-04 09:31:00":{"Open":349.5,"High":350.0,"Low":349.5,"Close":350.0,"Volume":900,"Dividends":0.0,"Stock Splits":0.0}}"""

    @Test
    fun `live asks for the ticker with the token, and its bars become chart points`() = runBlocking<Unit> {
        reply(200, bars)
        val points = StockLogic.points(market().live("AAPL"), ZoneId.of("UTC"))!!
        assertEquals(listOf(348.36, 350.0), points.map { it.y })
        assertEquals(60_000.0, points[1].x - points[0].x, 0.0)
        val request = taken()
        assertEquals("GET /stocks/live?ticker=AAPL", "${request.method} ${request.path}")
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
    }

    @Test
    fun `historical sends the range, and an index symbol is encoded`() = runBlocking<Unit> {
        reply(200, "{}")
        assertEquals(emptyList<StockLogic.Point>(), StockLogic.points(market().historical("^NSEI", "2026-11-27", "2026-12-04")))
        assertEquals("/stocks/historical?ticker=%5ENSEI&start_date=2026-11-27&end_date=2026-12-04", taken().path)
    }

    @Test
    fun `signed out, no token is sent`() = runBlocking<Unit> {
        reply(200, "{}")
        market(token = null).live("AAPL")
        assertNull(taken().getHeader("Authorization"))
    }

    @Test
    fun `anything but a 200 object throws, so the page keeps its chart`() {
        val bad = listOf(401 to """{"detail":"invalid-token"}""", 429 to """{"detail":"market-rate-limited"}""",
            502 to """{"detail":"market-unavailable"}""", 503 to "", 200 to "not json", 200 to "[]")
        for ((code, body) in bad) {
            reply(code, body)
            assertThrows("$code $body", Exception::class.java) { runBlocking { market().live("AAPL") } }
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertThrows(Exception::class.java) { runBlocking { market().historical("AAPL", "2026-11-01", "2026-12-01") } }
    }

    @Test
    fun `a non-200 is a StockMarketException naming the status`() {
        reply(502, """{"detail":"market-unavailable"}""")
        val e = assertThrows(StockMarketException::class.java) { runBlocking { market().live("AAPL") } }
        assertEquals("502", e.message)
    }
}
