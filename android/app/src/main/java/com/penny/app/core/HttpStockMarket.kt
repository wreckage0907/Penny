package com.penny.app.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Backend slice B7: [StockMarket] from the Penny API (backend/penny_api/stocks.py),
 * which serves the legacy `/stocks/live` and `/stocks/historical` (Yahoo
 * Finance, the legacy yfinance shape) with the signed-in user's token.
 * Main-safe ([send]); anything but a 200 JSON object throws
 * [StockMarketException], and the stock page keeps its previous chart
 * (Flutter only printed failures).
 */
class HttpStockMarket(
    baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = pennyHttpClient(),
) : StockMarket {
    private val base = baseUrl.trimEnd('/').toHttpUrl()

    override suspend fun live(ticker: String): JsonObject =
        get("live", "ticker" to ticker)

    override suspend fun historical(ticker: String, startDate: String, endDate: String): JsonObject =
        get("historical", "ticker" to ticker, "start_date" to startDate, "end_date" to endDate)

    private suspend fun get(route: String, vararg query: Pair<String, String>): JsonObject {
        // Query values are encoded ("^NSEI" → "%5ENSEI"); Flutter sent them raw.
        val url = base.newBuilder().addPathSegment("stocks").addPathSegment(route)
            .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val reply = client.send(Request.Builder().url(url).get().bearer(token()).build())
        if (reply.code != 200) throw StockMarketException("${reply.code}")
        return Json.parseToJsonElement(reply.body) as? JsonObject
            ?: throw StockMarketException("Invalid response format")
    }
}

class StockMarketException(message: String) : RuntimeException(message)
