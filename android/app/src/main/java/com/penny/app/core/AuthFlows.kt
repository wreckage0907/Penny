package com.penny.app.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Backend user directory: `GET/POST /onboarding/{username}` and
 * `POST /set-custom-claims` (backend/routers/onboarding.py). Payloads stay
 * raw JSON (`{"user": {...}}`) like the 002 client, so screens read them with
 * the same Dart-shaped logic whatever implements this.
 */
interface UserDirectory {
    /** 200 → the stored document; 404 → null. */
    suspend fun getUser(username: String): JsonObject?

    /** POST; failures throw with the Dart message the screen renders. */
    suspend fun createUser(username: String, profile: NewUser): JsonObject

    suspend fun setCustomClaims(uid: String, username: String, fullName: String)

    /** `PUT /onboarding/{username}`: false = 404 (no such user). */
    suspend fun updateUser(username: String, firstName: String, lastName: String, email: String, phone: String): Boolean

    /** `DELETE /onboarding/{username}`: false = 404. Also drops the user's data (see fake). */
    suspend fun deleteUser(username: String): Boolean

    /** `PUT /update-custom-claims/{uid}`: true = 200. */
    suspend fun updateCustomClaims(uid: String, username: String, fullName: String): Boolean

    /** `DELETE /delete-custom-claims/{uid}` (response ignored by the app). */
    suspend fun deleteCustomClaims(uid: String)

    /**
     * v2.1 "Email or username" sign-in needs an email → username lookup the
     * old backend never had. Default null (no such account); fakes implement
     * it by scanning. **Needs maintainer eyes for the real stack.**
     */
    suspend fun usernameForEmail(email: String): String? = null

    /**
     * Sign-up's availability check (frame 03). Default: no profile document
     * under that name. The Penny API answers publicly (B2) because profiles
     * there are owner-only.
     */
    suspend fun isUsernameAvailable(username: String): Boolean = getUser(username) == null

    /**
     * Whether onboarding could ever accept [username] (B2: the Penny API's
     * rule). Checked before sign-up creates an account it couldn't finish.
     */
    fun isValidUsername(username: String): Boolean = true
}

/** NewUser (onboarding_page.dart:15-29). */
data class NewUser(
    val username: String,
    val firstName: String,
    val lastName: String,
    val email: String,
    val phoneNo: String,
)

/** Thrown by [UserDirectory.createUser]; `message` is Dart's `$e` text. */
class OnboardingException(message: String) : RuntimeException(message)

/**
 * In-memory mimic of the onboarding router: POST overwrites any existing
 * username (no uniqueness check, coins reset to 0), GET 404s unknown names,
 * custom claims land on the fake auth account. An empty or slash-containing
 * username never reaches the handler (FastAPI 404 "Not Found").
 */
class FakeUserDirectory(
    private val auth: FakeAuthService,
    /** delete_user also deletes the expenses/chatbot docs and profile blobs. */
    private val onUserDeleted: (String) -> Unit = {},
) : UserDirectory {
    private val docs = linkedMapOf<String, JsonObject>()

    override suspend fun getUser(username: String): JsonObject? =
        if (username.isEmpty() || '/' in username) null else docs[username]

    override suspend fun createUser(username: String, profile: NewUser): JsonObject {
        if (username.isEmpty() || '/' in username) {
            throw OnboardingException("Exception: Failed to post user data: {\"detail\":\"Not Found\"}")
        }
        val doc = buildJsonObject {
            put(
                "user",
                buildJsonObject {
                    put("firstName", profile.firstName)
                    put("lastName", profile.lastName)
                    put("email", profile.email)
                    put("phone", profile.phoneNo)
                    put("coins", 0)
                },
            )
        }
        docs[username] = doc
        return doc
    }

    override suspend fun setCustomClaims(uid: String, username: String, fullName: String) {
        auth.setCustomClaims(uid, mapOf("username" to username, "fullName" to fullName))
    }

    /** update_user REPLACES the `user` map — `coins` is dropped (backend quirk). */
    override suspend fun updateUser(username: String, firstName: String, lastName: String, email: String, phone: String): Boolean {
        if (getUser(username) == null) return false
        docs[username] = buildJsonObject {
            put("user", buildJsonObject {
                put("firstName", firstName)
                put("lastName", lastName)
                put("email", email)
                put("phone", phone)
            })
        }
        return true
    }

    override suspend fun deleteUser(username: String): Boolean {
        if (getUser(username) == null) return false
        docs.remove(username)
        onUserDeleted(username)
        return true
    }

    override suspend fun updateCustomClaims(uid: String, username: String, fullName: String): Boolean {
        auth.setCustomClaims(uid, mapOf("username" to username, "fullName" to fullName))
        return true
    }

    override suspend fun deleteCustomClaims(uid: String) {
        auth.deleteCustomClaims(uid)
    }

    /** v2.1 email → username (case-insensitive), by scanning the docs. */
    override suspend fun usernameForEmail(email: String): String? {
        val wanted = email.lowercase()
        return docs.entries.firstOrNull { (_, doc) ->
            val user = doc["user"] as? JsonObject
            (user?.get("email") as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase() == wanted
        }?.key
    }

    companion object {
        /** Directory with the demo account onboarded (username "demo"). */
        suspend fun demo(auth: FakeAuthService, onUserDeleted: (String) -> Unit = {}): FakeUserDirectory {
            val dir = FakeUserDirectory(auth, onUserDeleted)
            dir.createUser("demo", NewUser("demo", "Demo", "User", FakeAuthService.DEMO_EMAIL, "+1 555 0100"))
            val uid = auth.uidOf(FakeAuthService.DEMO_EMAIL)
            if (uid != null) dir.setCustomClaims(uid, "demo", "Demo User")
            return dir
        }
    }
}

/** SharedPreferences keys auth.dart uses (`username`, `fullName`). */
interface UserPrefs {
    suspend fun saveUsername(username: String)
    suspend fun saveFullName(fullName: String)
    suspend fun username(): String?
    suspend fun fullName(): String?
    suspend fun clear()
}

/** Process-local prefs (the fake session is process-local too). */
class InMemoryUserPrefs : UserPrefs {
    private var username: String? = null
    private var fullName: String? = null
    override suspend fun saveUsername(username: String) { this.username = username }
    override suspend fun saveFullName(fullName: String) { this.fullName = fullName }
    override suspend fun username(): String? = username
    override suspend fun fullName(): String? = fullName
    override suspend fun clear() { username = null; fullName = null }
}

/** Where a flow sends the user next; NOTHING = Flutter only `print`s. */
enum class AuthNext { HOME, ONBOARDING, NOTHING }

/**
 * The decision logic of the auth pages, independent of Compose:
 * login.dart:32-60,185-203; signup.dart:151-158; onboarding_page.dart:268-305;
 * the social branches login.dart:113-157 / signup.dart:80-123.
 */
object AuthFlows {

    /**
     * getUserData (login.dart:32-60): `{'email': user.email, 'fullName':
     * '${firstName} ${lastName}'}` — Dart interpolates null as "null".
     * A missing `user` key, a 404, or a non-string email yields no email.
     */
    fun emailAndFullName(doc: JsonObject?): Pair<String?, String?> {
        val user = doc?.get("user") as? JsonObject ?: return null to null
        val email = user["email"]
        if (email != null && !(email is JsonPrimitive && (email.isString || email.content == "null"))) {
            return null to null // Dart: TypeError building Map<String, String?> → caught → nulls
        }
        fun part(key: String): String = (user[key] as? JsonPrimitive)?.content ?: "null"
        val emailText = (email as? JsonPrimitive)?.takeIf { it.isString }?.content
        return emailText to "${part("firstName")} ${part("lastName")}"
    }

    /**
     * "Sign In" (login.dart:185-203): username → directory email → auth
     * login; on success save username + fullName and go home. Every failure
     * (unknown username, wrong password, network) is silent in Flutter.
     */
    suspend fun login(
        username: String,
        password: String,
        directory: UserDirectory,
        auth: AuthService,
        prefs: UserPrefs,
    ): AuthNext {
        val doc = try {
            directory.getUser(username)
        } catch (e: Exception) {
            null
        }
        val (email, fullName) = emailAndFullName(doc)
        if (email == null) return AuthNext.NOTHING
        auth.login(email, password) ?: return AuthNext.NOTHING
        prefs.saveUsername(username)
        if (fullName != null) prefs.saveFullName(fullName)
        return AuthNext.HOME
    }

    /**
     * The login button (frame 01, "Email or username"). With a
     * [ServerSideLogin] auth (the Penny API, B2) the server resolves the
     * identifier; the username then comes from the account's claims, and an
     * account that never finished onboarding goes to onboarding. Otherwise
     * the v1 path: resolve through the directory, then [login].
     */
    suspend fun signIn(
        input: String,
        password: String,
        directory: UserDirectory,
        auth: AuthService,
        prefs: UserPrefs,
    ): AuthNext {
        if (auth !is ServerSideLogin) {
            val username = resolveLoginIdentifier(input, directory) ?: return AuthNext.NOTHING
            return login(username, password, directory, auth, prefs)
        }
        val identifier = input.trim()
        if (identifier.isEmpty()) return AuthNext.NOTHING
        auth.loginWithIdentifier(identifier, password) ?: return AuthNext.NOTHING
        val claims = auth.customClaims().orEmpty()
        // A previous account's username / fullName must not outlive it.
        prefs.clear()
        val username = claims["username"] ?: return AuthNext.ONBOARDING
        prefs.saveUsername(username)
        claims["fullName"]?.let { prefs.saveFullName(it) }
        return AuthNext.HOME
    }

    /** "Sign Up" (signup.dart:151-158): success → onboarding, else silent. */
    suspend fun signUp(email: String, password: String, auth: AuthService): AuthNext =
        if (auth.signUp(email, password) != null) AuthNext.ONBOARDING else AuthNext.NOTHING

    /** Google button: onboarding only for a new user (login.dart:115-120). */
    fun afterGoogle(result: SocialSignIn): AuthNext = when {
        result.user == null -> AuthNext.NOTHING
        result.isNewUser -> AuthNext.ONBOARDING
        else -> AuthNext.HOME
    }

    /**
     * GitHub button: login.dart:148 also onboards when the username claim is
     * missing; signup.dart:115 checks `isNewUser` only — both kept.
     */
    fun afterGithub(result: SocialSignIn, onLoginPage: Boolean): AuthNext = when {
        result.user == null -> AuthNext.NOTHING
        result.isNewUser || (onLoginPage && result.username == null) -> AuthNext.ONBOARDING
        else -> AuthNext.HOME
    }

    /**
     * signout (auth.dart:231-236): auth sign-out + clearUserData (removes the
     * `username` / `fullName` prefs); the caller then resets to login.
     */
    suspend fun signOut(auth: AuthService, prefs: UserPrefs) {
        auth.signOut()
        prefs.clear()
    }

    sealed interface OnboardingResult {
        data object Home : OnboardingResult
        data class Error(val snackbar: String) : OnboardingResult
    }

    /**
     * Submit (onboarding_page.dart:268-305): post the profile, then set the
     * custom claims for the signed-in user (fullName = "first last"), then
     * home. Any failure → SnackBar "An error occurred: $e".
     * The profile image upload (POST /prof) is not mimicked yet.
     */
    suspend fun submitOnboarding(
        user: NewUser,
        directory: UserDirectory,
        auth: AuthService,
    ): OnboardingResult = try {
        // B2: the Penny API refuses these anyway; say why before asking it.
        if (!directory.isValidUsername(user.username)) throw OnboardingException("Exception: $USERNAME_RULE")
        directory.createUser(user.username, user)
        val current = (auth.state.value as? AuthState.SignedIn)?.user
            ?: throw OnboardingException("Exception: No user is currently signed in")
        directory.setCustomClaims(current.uid, user.username, "${user.firstName} ${user.lastName}")
        OnboardingResult.Home
    } catch (e: OnboardingException) {
        OnboardingResult.Error("An error occurred: ${e.message}")
    } catch (e: Exception) {
        // Dart `catch (e)` catches everything (review 007): a real
        // implementation's transport error must still become the SnackBar.
        OnboardingResult.Error("An error occurred: $e")
    }

    /** B2: the Penny API's username rule (accounts.py `USERNAME`). */
    const val USERNAME_RULE = "Use up to 40 letters, numbers, '.', '_' or '-'."

    /** v2.1 sign-up-with-profile outcomes (artboard frame 03). */
    sealed interface SignUpResult {
        data object Home : SignUpResult
        data object UsernameTaken : SignUpResult
        data object InvalidUsername : SignUpResult
        data object Failed : SignUpResult
    }

    /**
     * Frame 03: "Choose your username … We check availability before locking
     * it." Availability is checked BEFORE the auth account is created, so a
     * taken name never strands an account. Then the old onboarding submit
     * (profile doc + claims) runs; the Onboarding screen survives only for
     * social/OTP accounts that still need a profile.
     */
    suspend fun signUpWithProfile(
        fullName: String,
        username: String,
        email: String,
        password: String,
        directory: UserDirectory,
        auth: AuthService,
    ): SignUpResult {
        if (username.isBlank() || '/' in username || !directory.isValidUsername(username)) {
            return SignUpResult.InvalidUsername
        }
        // B2: the HTTP directory throws offline or on a server error; that is
        // a failed sign-up (no account was created yet), not a crash.
        val available = try {
            directory.isUsernameAvailable(username)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return SignUpResult.Failed
        }
        if (!available) return SignUpResult.UsernameTaken
        if (auth.signUp(email, password) == null) return SignUpResult.Failed
        val first = fullName.trim().substringBefore(' ')
        val last = fullName.trim().substringAfter(' ', "")
        val result = submitOnboarding(NewUser(username, first, last, email, ""), directory, auth)
        return if (result is OnboardingResult.Home) SignUpResult.Home else SignUpResult.Failed
    }

    /**
     * Frame 01's "Email or username" field: an input containing '@' resolves
     * through the directory; anything else is a username already. Null = no
     * such account (the caller stays on the page, silently like Flutter).
     */
    suspend fun resolveLoginIdentifier(input: String, directory: UserDirectory): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        return if ('@' in text) directory.usernameForEmail(text) else text
    }
}
