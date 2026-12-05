package com.penny.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Backend slice B7: the stock page fetches from Compose (main dispatcher).
 * A 390-bar session arrives in pieces; it must not be read on Main
 * (NetworkOnMainThreadException, see [ExpenseServiceMainThreadTest]).
 */
class StockMarketMainThreadTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    @Test
    fun liveIsMainSafeWhenTheBodyArrivesSlowly() = runBlocking<Unit> {
        val bars = (0 until 30).joinToString(",", "{", "}") { m ->
            """"2026-12-04 09:${30 + m}:00":{"Open":1.0,"High":1.0,"Low":1.0,"Close":${100 + m}.5,"Volume":1,"Dividends":0.0,"Stock Splits":0.0}"""
        }
        server.enqueue(MockResponse().setBody(bars).throttleBody(256, 50, TimeUnit.MILLISECONDS))
        // Built off Main: MockWebServer.url() resolves its host name.
        val market = HttpStockMarket(server.url("").toString(), { "tok" })
        val points = withContext(Dispatchers.Main) { StockLogic.points(market.live("AAPL")) }
        assertEquals(30, points!!.size)
    }
}
