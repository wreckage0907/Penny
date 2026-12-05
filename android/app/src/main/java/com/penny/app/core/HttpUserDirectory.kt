package com.penny.app.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Backend slice B2: [UserDirectory] on the Penny API — the legacy
 * `/onboarding/{username}` profile document and custom-claims endpoints,
 * now owner-only (bearer [token]), plus the public username-availability
 * check sign-up needs. Messages on failure follow the Dart texts the
 * screens render ("Exception: Failed to post user data: <body>").
 */
class HttpUserDirectory(
    private val baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = pennyHttpClient(),
) : UserDirectory {

    private fun request(path: String, method: String = "GET", body: JsonObject? = null): Request {
        val payload: RequestBody? = body?.toString()?.toRequestBody(JSON_MEDIA)
        return Request.Builder().url("$baseUrl$path").bearer(token()).method(method, payload).build()
    }

    private fun profileBody(firstName: String, lastName: String, email: String, phone: String) =
        buildJsonObject {
            put("first_name", firstName); put("last_name", lastName)
            put("email", email); put("phone", phone)
        }

    /** The owner's profile document; null for 404, or for anyone else's (403). */
    override suspend fun getUser(username: String): JsonObject? {
        if (username.isEmpty() || '/' in username) return null
        val reply = client.send(request("/onboarding/$username"))
        return if (reply.code == 200) Json.parseToJsonElement(reply.body) as? JsonObject else null
    }

    /** The server's rule (accounts.py `USERNAME`); "." and ".." can't be a path segment. */
    override fun isValidUsername(username: String): Boolean =
        USERNAME.matches(username) && username != "." && username != ".."

    override suspend fun isUsernameAvailable(username: String): Boolean {
        if (!isValidUsername(username)) return false
        val reply = client.send(request("/usernames/$username"))
        if (reply.code != 200) throw OnboardingException("Exception: Failed to check username: ${reply.body}")
        return (Json.parseToJsonElement(reply.body) as JsonObject)["available"] == JsonPrimitive(true)
    }

    override suspend fun createUser(username: String, profile: NewUser): JsonObject {
        val reply = client.send(request(
            "/onboarding/$username", "POST",
            profileBody(profile.firstName, profile.lastName, profile.email, profile.phoneNo),
        ))
        if (reply.code != 200) throw OnboardingException("Exception: Failed to post user data: ${reply.body}")
        return Json.parseToJsonElement(reply.body) as JsonObject
    }

    override suspend fun setCustomClaims(uid: String, username: String, fullName: String) {
        val reply = client.send(request("/set-custom-claims", "POST", buildJsonObject {
            put("uid", uid); put("username", username); put("fullName", fullName)
        }))
        if (reply.code != 200) throw OnboardingException("Exception: Failed to set custom claims: ${reply.body}")
    }

    override suspend fun updateUser(username: String, firstName: String, lastName: String, email: String, phone: String): Boolean =
        client.send(request("/onboarding/$username", "PUT", profileBody(firstName, lastName, email, phone))).code == 200

    /**
     * 404 counts as done: the profile is already gone, e.g. a previous
     * delete-account attempt removed it and then failed a later step. A
     * retry must reach DELETE /auth/me instead of stopping here forever.
     */
    override suspend fun deleteUser(username: String): Boolean {
        // `DELETE /onboarding/` (an empty name) 404s, which would count as done.
        if (!isValidUsername(username)) return false
        return client.send(request("/onboarding/$username", "DELETE")).code.let { it == 200 || it == 404 }
    }

    override suspend fun updateCustomClaims(uid: String, username: String, fullName: String): Boolean =
        client.send(request("/update-custom-claims/$uid", "PUT", buildJsonObject {
            put("username", username); put("fullName", fullName)
        })).code == 200

    /**
     * Response ignored, as in the app (profile_settings.dart:149). Transport
     * errors too: DELETE /auth/me, the next step, removes the claims anyway.
     */
    override suspend fun deleteCustomClaims(uid: String) {
        try {
            client.send(request("/delete-custom-claims/$uid", "DELETE"))
        } catch (e: java.io.IOException) {
            // ignored, see above
        }
    }

    /** Not needed: the server resolves emails at login ([ServerSideLogin]). */
    override suspend fun usernameForEmail(email: String): String? = null

    internal companion object {
        /** The server's rule (accounts.py `USERNAME`). */
        val USERNAME = Regex("^[A-Za-z0-9_.-]{1,40}$")
    }
}
