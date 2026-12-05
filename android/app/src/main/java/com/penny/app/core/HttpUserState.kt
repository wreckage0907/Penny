package com.penny.app.core

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/*
 * Backend slice B3: the v2.1 seams that only had in-memory fakes, on the
 * Penny API (backend/penny_api/user_state.py). Every call carries the
 * signed-in user's token.
 *
 * Failure policy, matching how the screens already treat the expense API
 * (they render an empty month rather than crash): the display-only reads
 * degrade (no details, no allocations) instead of throwing into a
 * LaunchedEffect. Recording an allocation is a user action with a visible
 * confirmation, so it throws and the screen says it failed.
 */

/** The reply body as a JSON object, or null if it is not one. */
private fun objectOf(body: String): JsonObject? =
    try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (e: SerializationException) {
        null
    }

private fun Request.Builder.jsonBody(method: String, body: JsonObject): Request.Builder =
    method(method, body.toString().toRequestBody(JSON_MEDIA))

/**
 * [TransactionMeta] on `/meta/{user}`. Screens ask for one row's details at
 * a time, so a month is fetched once and served from memory; this
 * session's own writes are remembered on top, so a detail the server did
 * not take (offline) still shows until the app restarts.
 */
class HttpTransactionMeta(
    private val baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = pennyHttpClient(),
) : TransactionMeta {
    private data class Month(val user: String, val year: Int, val month: String)
    private data class Key(val category: String, val name: String)

    private val lock = Mutex()
    private var cachedFor: String? = null
    private val months = mutableMapOf<Month, Map<Key, TxDetail>>()
    private val written = mutableMapOf<Month, MutableMap<Key, TxDetail>>()

    /** Caches belong to one session: a new token (another account) starts clean. */
    private fun forCurrentSession() {
        val current = token()
        if (current != cachedFor) {
            months.clear()
            written.clear()
            cachedFor = current
        }
    }

    override suspend fun detail(user: String, year: Int, month: String, category: String, name: String): TxDetail =
        lock.withLock {
            forCurrentSession()
            val m = Month(user, year, month)
            val key = Key(category, name)
            written[m]?.get(key)?.let { return@withLock it }
            val fetched = months[m] ?: fetch(m)?.also { months[m] = it }
            fetched?.get(key) ?: TxDetail.ABSENT
        }

    override suspend fun put(user: String, year: Int, month: String, category: String, name: String, detail: TxDetail) {
        lock.withLock {
            forCurrentSession()
            written.getOrPut(Month(user, year, month)) { mutableMapOf() }[Key(category, name)] = detail
        }
        val body = buildJsonObject {
            put("year", year); put("month", month); put("category", category); put("name", name)
            put("day", detail.day); put("subcategory", detail.subcategory); put("payment", detail.payment)
        }
        try {
            client.send(Request.Builder().url(url(user)).bearer(token()).jsonBody("PUT", body).build())
        } catch (e: IOException) {
            // Display metadata only: the expense itself is saved; keep the
            // session copy rather than fail a save the user already saw.
        }
    }

    private fun url(user: String, year: Int? = null, month: String? = null) =
        "$baseUrl/".toHttpUrl().newBuilder().addPathSegment("meta").addPathSegment(user).apply {
            if (year != null) addQueryParameter("year", year.toString())
            if (month != null) addQueryParameter("month", month)
        }.build()

    /** The month's details, or null (not cached) when the server can't say. */
    private suspend fun fetch(m: Month): Map<Key, TxDetail>? {
        val reply = try {
            client.send(Request.Builder().url(url(m.user, m.year, m.month)).bearer(token()).build())
        } catch (e: IOException) {
            return null
        }
        if (reply.code != 200) return null
        val entries = objectOf(reply.body)?.get("entries") as? JsonArray ?: return null
        return entries.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val category = (o["category"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            Key(category, name) to TxDetail(
                day = (o["day"] as? JsonPrimitive)?.intOrNull,
                subcategory = (o["subcategory"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull,
                payment = (o["payment"] as? JsonPrimitive)?.contentOrNull ?: TxDetail.ABSENT.payment,
            )
        }.toMap()
    }
}

/** Why [HttpAllocationStore.record] failed: the server's answer or the transport. */
class AllocationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** [AllocationStore] on `/allocations/{user}`, in recording order. */
class HttpAllocationStore(
    private val baseUrl: String,
    private val token: () -> String?,
    private val client: OkHttpClient = pennyHttpClient(),
) : AllocationStore {

    private fun url(user: String, year: Int? = null, month: String? = null) =
        "$baseUrl/".toHttpUrl().newBuilder().addPathSegment("allocations").addPathSegment(user).apply {
            if (year != null) addQueryParameter("year", year.toString())
            if (month != null) addQueryParameter("month", month)
        }.build()

    override suspend fun record(user: String, allocation: Allocation) {
        val body = buildJsonObject {
            put("kind", allocation.kind.name); put("label", allocation.label); put("amount", allocation.amount)
            put("year", allocation.year); put("month", allocation.month)
        }
        val reply = try {
            client.send(Request.Builder().url(url(user)).bearer(token()).jsonBody("POST", body).build())
        } catch (e: IOException) {
            throw AllocationException("Could not record the allocation: ${e.message}", e)
        }
        if (reply.code != 200) throw AllocationException("Could not record the allocation: ${reply.body}")
    }

    /** The month's allocations; none when the server can't be read. */
    override suspend fun forMonth(user: String, year: Int, month: String): List<Allocation> {
        val reply = try {
            client.send(Request.Builder().url(url(user, year, month)).bearer(token()).build())
        } catch (e: IOException) {
            return emptyList()
        }
        if (reply.code != 200) return emptyList()
        val list = objectOf(reply.body)?.get("allocations") as? JsonArray ?: return emptyList()
        return list.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val kind = AllocationKind.entries.firstOrNull { it.name == (o["kind"] as? JsonPrimitive)?.contentOrNull }
                ?: return@mapNotNull null
            Allocation(
                kind = kind,
                label = (o["label"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null,
                amount = (o["amount"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null,
                year = year,
                month = month,
            )
        }
    }
}

/**
 * The wire form of [LearnState] (`/learn/me` stores it whole). Decoding is
 * strict: a stored journey with fields this app doesn't know (a newer
 * format) is unreadable, never silently read as an empty journey that the
 * next change would then save over the real one.
 */
object LearnStateJson {
    private val json = Json

    fun encode(state: LearnState): JsonObject = json.encodeToJsonElement(LearnState.serializer(), state).jsonObject

    /** Null when the stored journey can't be read as this app's [LearnState]. */
    fun decode(stored: JsonObject): LearnState? =
        try {
            json.decodeFromJsonElement(LearnState.serializer(), stored)
        } catch (e: Exception) {
            null // SerializationException, a malformed date (DateTimeParseException), …
        }
}

/**
 * [LearnStore] on `/learn/me`: one journey per account. Signing in loads
 * the account's saved journey (a new account starts from [LearnState]());
 * signing out clears it. [set] shows the new state at once and saves it.
 *
 * The journey is only ever saved on top of the account's loaded journey.
 * A change made before it loaded (offline at sign-in, or a tap during the
 * load) was computed from the empty placeholder: it stays on screen but is
 * never saved over the account's real progress; the next change retries
 * the load first. A failed save is retried by the next change (each save
 * sends the whole state). Two devices: the last save wins.
 *
 * Every request goes out with [credentials] read once, as a (uid, token)
 * pair, and only when that uid is the account whose journey is shown: a
 * token that already belongs to the next account (before this store has
 * seen the sign-in) never carries the previous account's journey.
 */
class HttpLearnStore(
    private val baseUrl: String,
    private val credentials: () -> Pair<String, String>?,
    auth: StateFlow<AuthState>,
    scope: CoroutineScope,
    private val client: OkHttpClient = pennyHttpClient(),
) : LearnStore {
    private val _state = MutableStateFlow(LearnState())
    override val state: StateFlow<LearnState> = _state.asStateFlow()

    private val lock = Mutex()
    /** Bumped on every sign-in / sign-out: a change from an older session is dropped. */
    @Volatile private var session = 0L
    /** The signed-in account; signed out, there is no journey to change. */
    private var account: String? = null
    /** The account's journey has been loaded into [state]. */
    @Volatile private var loaded = false
    /** …and the server had none (a new account): changes on the placeholder are real. */
    private var loadedEmpty = false

    init {
        scope.launch {
            auth.map { (it as? AuthState.SignedIn)?.user?.uid }.distinctUntilChanged().collectLatest { uid ->
                lock.withLock {
                    session += 1
                    account = uid
                    loaded = false
                    loadedEmpty = false
                    _state.value = LearnState()
                    if (uid != null) loadLocked(uid, credentials())
                }
            }
        }
    }

    override suspend fun set(state: LearnState) {
        val mySession = session
        val basedOnLoaded = loaded
        val creds = credentials()
        lock.withLock {
            val uid = account
            if (mySession != session || uid == null || creds?.first != uid) return
            if (!basedOnLoaded) {
                if (!loaded) loadLocked(uid, creds)
                when {
                    !loaded -> { _state.value = state; return } // still unreachable: on screen only
                    !loadedEmpty -> return // the account's real journey replaced the placeholder
                }
            }
            _state.value = state
            save(state, creds.second)
        }
    }

    private suspend fun loadLocked(uid: String, creds: Pair<String, String>?) {
        if (creds?.first != uid) return // the token is not this account's (yet)
        val reply = try {
            client.send(Request.Builder().url("$baseUrl/learn/me").bearer(creds.second).build())
        } catch (e: IOException) {
            return
        }
        if (reply.code != 200) return
        val answer = objectOf(reply.body) ?: return
        when (val stored = answer["state"]) {
            null, JsonNull -> {
                loadedEmpty = true
                _state.value = LearnState()
            }
            is JsonObject -> {
                // Unreadable (a newer app's format?): never overwrite it.
                _state.value = LearnStateJson.decode(stored) ?: return
                loadedEmpty = false
            }
            else -> return
        }
        loaded = true
    }

    private suspend fun save(state: LearnState, token: String) {
        val body = buildJsonObject { put("state", LearnStateJson.encode(state)) }
        try {
            client.send(Request.Builder().url("$baseUrl/learn/me").bearer(token).jsonBody("PUT", body).build())
        } catch (e: IOException) {
            // Kept on screen; the next change saves the whole state again.
        }
        // After a save, the journey on the server is this one.
        loadedEmpty = false
    }
}
