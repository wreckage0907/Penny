package com.penny.app.core

import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The Penny API answered a picture request with something unexpected. */
class ProfileImageException(message: String) : IOException(message)

/**
 * Backend slice B5: [ProfileImages] on the Penny API's `/prof/{username}`
 * (backend/penny_api/pictures.py), replacing Firebase Storage.
 *
 * [readImage] turns the picked image (a content:// URI from the photo
 * picker in the app; a file path in tests) into the bytes to upload. The
 * app's reader downscales it to an avatar-sized JPEG; the server reads the
 * type from the bytes and refuses anything over 1 MiB.
 *
 * Contract as the seam documents it: [imageUrl] throws on transport errors
 * and non-200s (screens catch and show initials); [upload] and [delete]
 * answer whether the server said 200 and throw on transport errors.
 */
class HttpProfileImages(
    private val baseUrl: String,
    private val token: () -> String?,
    private val readImage: suspend (String) -> ByteArray = ::readFile,
    private val client: OkHttpClient = pennyHttpClient(),
) : ProfileImages {

    private fun url(username: String): String = "$baseUrl/prof/$username"

    override suspend fun imageUrl(username: String): String? {
        // Screens pass "" before the username is known: no picture, no request.
        if (!validUsername(username)) return null
        val reply = client.send(Request.Builder().url(url(username)).bearer(token()).build())
        if (reply.code != 200) throw ProfileImageException("picture link answered ${reply.code}")
        val json = try {
            Json.parseToJsonElement(reply.body) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: throw ProfileImageException("picture link answered something that is not a JSON object")
        return when (val url = json["url"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> url.takeIf { it.isString && it.content.startsWith("http") }?.content
                ?: throw ProfileImageException("picture link is not a URL")
            else -> throw ProfileImageException("picture link is not a URL")
        }
    }

    override suspend fun upload(username: String, localImage: String): Boolean {
        if (!validUsername(username)) return false
        val bytes = readImage(localImage)
        val request = Request.Builder().url(url(username)).bearer(token())
            .put(bytes.toRequestBody(OCTET_STREAM)).build()
        return client.send(request).code == 200
    }

    override suspend fun delete(username: String): Boolean {
        if (!validUsername(username)) return false
        return client.send(Request.Builder().url(url(username)).bearer(token()).delete().build()).code == 200
    }

    companion object {
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /** The server's username rule: anything else would not name one path segment. */
        internal fun validUsername(username: String): Boolean =
            HttpUserDirectory.USERNAME.matches(username) && username != "." && username != ".."

        /** A plain file path (or file:// URI), for tests and the JVM. */
        suspend fun readFile(path: String): ByteArray = File(path.removePrefix("file://")).readBytes()
    }
}
