package com.penny.app.core

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Backend slice B6: [CourseContent] from the Penny API (backend/penny_api/content.py),
 * which serves the legacy `GET /subfolder` and `GET /get-file/{unit}/{file}`
 * (plus `…/titles`) with the signed-in user's token.
 *
 * [subfolders] never throws: the Learn screens call it unguarded, and the
 * Flutter rule for `fetchFolderNames` is that any failure leaves the list
 * empty ([CourseFlows.modules] of `{}`). [file] throws
 * [CourseContentException] on anything but a 200 JSON object, as the fake
 * does for a missing lesson; its callers show "Failed to load content".
 */
class HttpCourseContent(
    baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = pennyHttpClient(),
) : CourseContent {
    private val base = baseUrl.trimEnd('/').toHttpUrl()

    override suspend fun subfolders(): JsonObject = try {
        get("subfolder")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        JsonObject(emptyMap())
    }

    override suspend fun file(subfolder: String, fileName: String): JsonObject {
        // The server's names are one plain path segment; anything else is
        // never a lesson, so it is not asked for.
        if (!SEGMENT.matches(subfolder) || !SEGMENT.matches(fileName)) throw CourseContentException("404")
        return try {
            get("get-file", subfolder, fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CourseContentException) {
            throw e
        } catch (e: Exception) {
            throw CourseContentException(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun get(vararg segments: String): JsonObject {
        val url = base.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()
        val reply = client.send(Request.Builder().url(url).get().bearer(token()).build())
        if (reply.code != 200) throw CourseContentException("${reply.code}")
        return Json.parseToJsonElement(reply.body) as? JsonObject
            ?: throw CourseContentException("Invalid response format")
    }

    companion object {
        /** backend/penny_api/content.py SEGMENT. */
        internal val SEGMENT = Regex("^[A-Za-z0-9_-]{1,80}$")
    }
}
