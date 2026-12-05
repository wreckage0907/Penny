package com.penny.app.core

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** What a signed-in device remembers between launches. */
@Serializable
data class StoredSession(
    val token: String,
    val uid: String,
    val email: String,
    val claims: Map<String, String> = emptyMap(),
)

/** Where the session lives: app-private storage on Android, memory in tests. */
interface SessionStore {
    fun read(): StoredSession?
    fun write(session: StoredSession?)
}

class InMemorySessionStore(private var session: StoredSession? = null) : SessionStore {
    override fun read(): StoredSession? = session
    override fun write(session: StoredSession?) { this.session = session }
}

/**
 * Backend slice B2: [AuthService] on the Penny API's `/auth/...` (JWT bearer
 * tokens, maintainer decision 2026-12-05). Replaces Firebase Auth.
 *
 * - A stored session signs the app in at launch without the network
 *   (Firebase persisted its session too); [customClaims] re-reads
 *   `/auth/me` and a revoked or expired token signs the app out.
 * - `signUp` / `login` return null on any failure, like auth.dart.
 * - Google and Phone OTP are not available yet ([supportsSocialSignIn]).
 * - Thrown [AuthFailure] texts reuse the Firebase texts the screens show.
 */
class HttpAuthService(
    private val baseUrl: String,
    private val store: SessionStore,
    private val client: OkHttpClient = pennyHttpClient(),
) : AuthService, ServerSideLogin {
    @Volatile private var session: StoredSession? = store.read()

    private val _state = MutableStateFlow<AuthState>(
        session?.let { AuthState.SignedIn(PennyUser(it.uid, it.email)) } ?: AuthState.SignedOut,
    )
    override val state: StateFlow<AuthState> = _state.asStateFlow()

    /** The bearer token for other Penny API clients (null = signed out). */
    fun token(): String? = session?.token

    /** (uid, token) of the signed-in account, read together (null = signed out). */
    fun credentials(): Pair<String, String>? = session?.let { it.uid to it.token }

    override val supportsSocialSignIn: Boolean get() = false

    /**
     * [remember] only if the session is still the one a request started
     * with: a late answer for an old token must not sign out, or bring
     * back, an account the device has moved on from.
     */
    private fun rememberIfCurrent(started: StoredSession, next: StoredSession?) {
        if (session?.token == started.token) remember(next)
    }

    private fun remember(next: StoredSession?) {
        session = next
        store.write(next)
        _state.value = next?.let { AuthState.SignedIn(PennyUser(it.uid, it.email)) } ?: AuthState.SignedOut
    }

    private fun post(path: String, body: JsonObject, token: String? = null): Request =
        Request.Builder().url("$baseUrl$path").bearer(token)
            .post(body.toString().toRequestBody(JSON_MEDIA)).build()

    private fun sessionFrom(reply: HttpReply): StoredSession {
        val json = Json.parseToJsonElement(reply.body) as JsonObject
        return StoredSession(
            token = json.string("token"),
            uid = json.string("uid"),
            email = json.string("email"),
            claims = claimsOf(json),
        )
    }

    /** POST credentials; on 200 the device is signed in as that account. */
    private suspend fun open(path: String, body: JsonObject): PennyUser? {
        val reply = try {
            client.send(post(path, body))
        } catch (e: IOException) {
            return null // Firebase's network-request-failed was a null too
        }
        if (reply.code != 200) return null
        val next = try {
            sessionFrom(reply)
        } catch (e: Exception) {
            return null // a malformed answer is a failed sign-in, not a crash
        }
        remember(next)
        return PennyUser(next.uid, next.email)
    }

    override suspend fun signUp(email: String, password: String): PennyUser? =
        open("/auth/signup", buildJsonObject { put("email", email); put("password", password) })

    override suspend fun login(email: String, password: String): PennyUser? =
        loginWithIdentifier(email, password)

    override suspend fun loginWithIdentifier(identifier: String, password: String): PennyUser? =
        open("/auth/login", buildJsonObject { put("identifier", identifier); put("password", password) })

    /** Sign-out is local: forget the token (it stays valid until it expires). */
    override suspend fun signOut() = remember(null)

    /**
     * Fresh claims from `/auth/me` (onboarding sets them server-side). A 401
     * means the token was revoked or expired: sign out. Offline: the claims
     * remembered from the last answer.
     */
    override suspend fun customClaims(): Map<String, String>? {
        val current = session ?: return null
        val reply = try {
            client.send(Request.Builder().url("$baseUrl/auth/me").bearer(current.token).get().build())
        } catch (e: IOException) {
            return current.claims
        }
        return when (reply.code) {
            200 -> {
                val claims = (runCatching { Json.parseToJsonElement(reply.body) }.getOrNull() as? JsonObject)
                    ?.let(::claimsOf) ?: return current.claims
                rememberIfCurrent(current, session?.copy(claims = claims))
                claims
            }
            401 -> { rememberIfCurrent(current, null); null }
            else -> current.claims
        }
    }

    override suspend fun signInWithProvider(provider: SocialProvider): SocialSignIn =
        SocialSignIn(user = null, error = SOCIAL_UNAVAILABLE)

    override suspend fun verifyPhoneNumber(phoneNumber: String): Boolean = false

    override suspend fun signInWithSmsCode(smsCode: String): Boolean = false

    override suspend fun changePassword(currentPassword: String, newPassword: String) {
        val current = session ?: throw AuthFailure("Exception: No user currently signed in")
        val reply = try {
            client.send(post("/auth/password", buildJsonObject {
                put("current_password", currentPassword); put("new_password", newPassword)
            }, current.token))
        } catch (e: IOException) {
            throw AuthFailure(NETWORK_FAILED)
        }
        when (reply.code) {
            200 -> {
                val token = try {
                    (Json.parseToJsonElement(reply.body) as JsonObject).string("token")
                } catch (e: Exception) {
                    throw AuthFailure("Exception: Failed to change password: ${reply.body}")
                }
                rememberIfCurrent(current, current.copy(token = token))
            }
            401 -> throw AuthFailure(FakeAuthService.INVALID_CREDENTIAL)
            400 -> throw AuthFailure(FakeAuthService.WEAK_PASSWORD)
            else -> throw AuthFailure("Exception: Failed to change password: ${reply.body}")
        }
    }

    /**
     * DELETE /auth/me (cascades the user's data on the server). Signs out
     * locally even when the server says the token is already dead (401).
     * Transport errors throw, so ProfileFlows reports a failed deletion.
     */
    override suspend fun deleteCurrentUser() {
        val current = session ?: return
        val reply = client.send(
            Request.Builder().url("$baseUrl/auth/me").bearer(current.token).delete().build(),
        )
        if (reply.code == 403) throw AuthFailure(REQUIRES_RECENT_LOGIN)
        if (reply.code != 200 && reply.code != 401) {
            throw AuthFailure("Exception: Failed to delete account: ${reply.body}")
        }
        rememberIfCurrent(current, null)
    }

    /** Transport errors throw [IOException]; the recovery screen reports them. */
    override suspend fun requestPasswordReset(email: String): Boolean {
        val reply = client.send(post("/auth/reset/request", buildJsonObject { put("email", email) }))
        if (reply.code != 200) throw IOException("reset request failed: ${reply.code}")
        return (Json.parseToJsonElement(reply.body) as JsonObject)["sent"] == JsonPrimitive(true)
    }

    override suspend fun completePasswordReset(email: String, code: String, newPassword: String): ResetResult {
        val reply = client.send(post("/auth/reset/complete", buildJsonObject {
            put("email", email); put("code", code); put("new_password", newPassword)
        }))
        if (reply.code != 200) throw IOException("reset failed: ${reply.code}")
        return when ((Json.parseToJsonElement(reply.body) as JsonObject).string("result")) {
            "success" -> ResetResult.Success.also { remember(null) } // every session was revoked
            "expired-code" -> ResetResult.ExpiredCode
            "weak-password" -> ResetResult.WeakPassword
            else -> ResetResult.InvalidCode
        }
    }

    /**
     * POST /auth/reauthenticate for the signed-in account; false for a wrong
     * password or another account. Transport errors throw [IOException]: an
     * unreachable server is not a wrong password.
     */
    override suspend fun reauthenticate(email: String, password: String): Boolean {
        val current = session ?: return false
        if (!email.equals(current.email, ignoreCase = true)) return false
        val reply = client.send(post("/auth/reauthenticate", buildJsonObject { put("password", password) }, current.token))
        if (reply.code != 200) return false
        // The fresh token is what account deletion accepts for 5 minutes
        // (requires-recent-login); keep the old one if the answer has none.
        val fresh = runCatching { (Json.parseToJsonElement(reply.body) as JsonObject).string("token") }.getOrNull()
        if (fresh != null) rememberIfCurrent(current, current.copy(token = fresh))
        return true
    }

    companion object {
        const val SOCIAL_UNAVAILABLE = "Google and Phone sign-in aren't available yet. Use your email and password."
        /** Firebase's text for the same rule (deleting needs a recent sign-in). */
        const val REQUIRES_RECENT_LOGIN =
            "[firebase_auth/requires-recent-login] This operation is sensitive and requires recent authentication. Log in again before retrying this request."
        const val NETWORK_FAILED =
            "[firebase_auth/network-request-failed] A network error (such as timeout, interrupted connection or unreachable host) has occurred."

        private fun JsonObject.string(key: String): String =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IOException("Malformed Penny API response: missing '$key'")

        private fun claimsOf(json: JsonObject): Map<String, String> =
            (json["claims"] as? JsonObject)?.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { k to it }
            }?.toMap() ?: emptyMap()
    }
}
