package com.penny.app.core

import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Status code + UTF-8 body of a finished HTTP exchange. */
data class HttpReply(val code: Int, val body: String)

internal val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

/**
 * How long an idle connection may be reused: below uvicorn's 5 s keep-alive
 * (its default, and the Penny API's). Retries are off (a resent POST
 * /expenses appends twice), so a connection the server already closed would
 * fail the next tap without reaching the server: found live in B2, the
 * first sign-in after a pause said "Could not sign in" with no request in
 * the server log. OkHttp's own default keeps idle connections 5 minutes.
 */
const val PENNY_KEEP_ALIVE_MS = 4_000L

/** The Penny API client: no retries (Dart parity), short-lived idle connections. */
fun pennyHttpClient(keepAliveMs: Long = PENNY_KEEP_ALIVE_MS): OkHttpClient =
    OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(5, keepAliveMs, TimeUnit.MILLISECONDS))
        .build()

/**
 * Runs [request] and reads the status + body on OkHttp's callback thread, so
 * callers may sit on the main dispatcher (screens call services straight
 * from Compose; reading a still-arriving body there throws
 * NetworkOnMainThreadException). Transport failures throw [IOException].
 */
suspend fun OkHttpClient.send(request: Request): HttpReply =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use { HttpReply(it.code, it.body?.string() ?: "") }
                } catch (e: Exception) {
                    // IOException mid-body, or e.g. an unsupported charset:
                    // always resume, never leave the caller suspended.
                    cont.resumeWithException(e)
                    return
                }
                cont.resume(reply)
            }
        })
    }

/** `Authorization: Bearer <token>` when there is a token. */
internal fun Request.Builder.bearer(token: String?): Request.Builder =
    if (token == null) this else header("Authorization", "Bearer $token")
