package com.penny.app.core

import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private fun eventually(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
        Thread.sleep(10)
    }
}

/** Backend slice B3: [HttpTransactionMeta] on /meta/{user}. */
class HttpTransactionMetaTest {
    private lateinit var server: MockWebServer
    private var token: String? = "tok-1"
    private val may = """{"entries":[
        {"category":"Food & Dining","name":"BigBasket","day":18,"subcategory":"Groceries","payment":"UPI"},
        {"category":"Shopping","name":"Amazon","day":null,"subcategory":null,"payment":"Card"}]}"""

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun meta() = HttpTransactionMeta(server.url("").toString().trimEnd('/'), { token })
    private fun reply(code: Int, body: String = "{}") = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test
    fun `a month is fetched once, with the token, and every row is served from it`() = runBlocking<Unit> {
        reply(200, may)
        val meta = meta()
        assertEquals(TxDetail(18, "Groceries", "UPI"), meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket"))
        assertEquals(TxDetail(null, null, "Card"), meta.detail("ana", 2024, "May", "Shopping", "Amazon"))
        assertEquals(TxDetail.ABSENT, meta.detail("ana", 2024, "May", "Shopping", "Unknown"))
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("/meta/ana?year=2024&month=May", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
    }

    @Test
    fun `put sends the details, and they show without another fetch`() = runBlocking<Unit> {
        reply(200, may)
        reply(200, """{"ok":true}""")
        val meta = meta()
        meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket")
        meta.put("ana", 2024, "May", "Food & Dining", "BigBasket", TxDetail(3, null, "Cash"))
        assertEquals(TxDetail(3, null, "Cash"), meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket"))
        server.takeRequest()
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/meta/ana", put.path)
        assertEquals(
            Json.parseToJsonElement("""{"year":2024,"month":"May","category":"Food & Dining","name":"BigBasket","day":3,"subcategory":null,"payment":"Cash"}"""),
            Json.parseToJsonElement(put.body.readUtf8()),
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a put the server never gets still shows for the session and does not throw`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        reply(200, """{"entries":[]}""")
        val meta = meta()
        meta.put("ana", 2024, "May", "Food & Dining", "Tea", TxDetail(4, null, "UPI"))
        assertEquals(TxDetail(4, null, "UPI"), meta.detail("ana", 2024, "May", "Food & Dining", "Tea"))
    }

    @Test
    fun `an unreadable month shows no details and is asked for again next time`() = runBlocking<Unit> {
        reply(500, "oops")
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        reply(200, "not json")
        reply(200, may)
        val meta = meta()
        repeat(3) { assertEquals(TxDetail.ABSENT, meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket")) }
        assertEquals(TxDetail(18, "Groceries", "UPI"), meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket"))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `another session starts with nothing cached`() = runBlocking<Unit> {
        reply(200, may)
        reply(200, """{"entries":[]}""")
        val meta = meta()
        meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket")
        token = "tok-2" // signed out and in again (maybe someone else, same username after deletion)
        assertEquals(TxDetail.ABSENT, meta.detail("ana", 2024, "May", "Food & Dining", "BigBasket"))
        assertEquals(2, server.requestCount)
    }
}

/** Backend slice B3: [HttpAllocationStore] on /allocations/{user}. */
class HttpAllocationStoreTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun store() = HttpAllocationStore(server.url("").toString().trimEnd('/'), { "tok-1" })
    private fun reply(code: Int, body: String = "{}") = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test
    fun `record posts the allocation with the token`() = runBlocking<Unit> {
        reply(200, """{"ok":true}""")
        store().record("ana", Allocation(AllocationKind.GOAL, "Emergency Fund", 2150.0, 2024, "May"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/allocations/ana", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        assertEquals(
            Json.parseToJsonElement("""{"kind":"GOAL","label":"Emergency Fund","amount":2150.0,"year":2024,"month":"May"}"""),
            Json.parseToJsonElement(req.body.readUtf8()),
        )
    }

    @Test
    fun `record fails loudly when the server refuses or cannot be reached`() {
        reply(401, """{"detail":"invalid-token"}""")
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val sip = Allocation(AllocationKind.SIP, "Monthly SIP", 17000.0, 2024, "May")
        assertThrows(AllocationException::class.java) { runBlocking { store().record("ana", sip) } }
        assertThrows(AllocationException::class.java) { runBlocking { store().record("ana", sip) } }
    }

    @Test
    fun `forMonth reads the month in recording order`() = runBlocking<Unit> {
        reply(200, """{"allocations":[
            {"kind":"SIP","label":"Monthly SIP","amount":17000.0,"year":2024,"month":"May"},
            {"kind":"LOAN","label":"from a newer server","amount":1.0,"year":2024,"month":"May"},
            {"kind":"GOAL","label":"Emergency Fund","amount":2150,"year":2024,"month":"May"}]}""")
        assertEquals(
            listOf(
                Allocation(AllocationKind.SIP, "Monthly SIP", 17000.0, 2024, "May"),
                Allocation(AllocationKind.GOAL, "Emergency Fund", 2150.0, 2024, "May"),
            ),
            store().forMonth("ana", 2024, "May"),
        )
        assertEquals("/allocations/ana?year=2024&month=May", server.takeRequest().path)
    }

    @Test
    fun `forMonth shows none rather than crash a screen when the server can't say`() = runBlocking<Unit> {
        reply(500, "oops")
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        reply(200, "[]")
        repeat(3) { assertEquals(emptyList<Allocation>(), store().forMonth("ana", 2024, "May")) }
    }
}

/** Backend slice B3: [HttpLearnStore] on /learn/me, one journey per account. */
class HttpLearnStoreTest {
    private lateinit var server: MockWebServer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val auth = MutableStateFlow<AuthState>(AuthState.SignedOut)
    private var token: String? = null

    /** The server's journeys, by token (one account each). */
    private val stored = ConcurrentHashMap<String, String>()
    private val puts = CopyOnWriteArrayList<Pair<String?, JsonObject>>()
    @Volatile private var offline = false
    /** Holds every GET /learn/me until counted down. */
    @Volatile private var loadGate: CountDownLatch? = null

    private val journey = LearnState(
        coins = 240,
        streakDays = 5,
        completed = setOf(LessonKey("Personal Finance", 0), LessonKey("Personal Finance", 1)),
        quizBest = mapOf("Personal Finance" to 4),
        quizRewarded = setOf("Personal Finance"),
        savedSession = QuizSession("Budgeting", 5, listOf(QuizAnswer(0, 2, true))),
        badges = setOf("Personal Finance"),
        lastActiveDay = LocalDate.of(2026, 12, 5),
        lastOutcome = QuizOutcome(4, 5, 60, true, 4, 240),
        lastSession = QuizSession("Personal Finance", 5, listOf(QuizAnswer(0, 1, false))),
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (offline) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                val bearer = request.getHeader("Authorization")?.removePrefix("Bearer ")
                return when (request.method) {
                    "GET" -> {
                        loadGate?.await(5, TimeUnit.SECONDS)
                        val state = bearer?.let { stored[it] } ?: "null"
                        MockResponse().setBody("""{"state":$state}""")
                    }
                    else -> {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        puts += bearer to body["state"]!!.jsonObject
                        bearer?.let { stored[it] = body["state"].toString() }
                        MockResponse().setBody("""{"ok":true}""")
                    }
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        loadGate?.countDown()
        server.shutdown()
    }

    /** The auth service's (uid, token): tokens here are "tok-<uid>". */
    private fun store() = HttpLearnStore(
        server.url("").toString().trimEnd('/'), { token?.let { it.removePrefix("tok-") to it } }, auth, scope,
    )

    private fun signIn(uid: String) {
        token = "tok-$uid"
        auth.value = AuthState.SignedIn(PennyUser(uid, "$uid@penny.app"))
    }

    private fun save(uid: String, state: LearnState) {
        stored["tok-$uid"] = LearnStateJson.encode(state).toString()
    }

    @Test
    fun `the wire form round-trips every field`() {
        assertEquals(journey, LearnStateJson.decode(LearnStateJson.encode(journey)))
        assertEquals("2026-12-05", LearnStateJson.encode(journey)["lastActiveDay"].toString().trim('"'))
        assertEquals(LearnState(), LearnStateJson.decode(JsonObject(emptyMap())))
    }

    @Test
    fun `a journey in a format this app doesn't know is unreadable, not empty`() {
        assertEquals(null, LearnStateJson.decode(Json.parseToJsonElement("""{"coins":5,"coinz":7}""").jsonObject))
        assertEquals(null, LearnStateJson.decode(Json.parseToJsonElement("""{"lastActiveDay":"05/12/2026"}""").jsonObject))
    }

    @Test
    fun `a stored journey with a malformed date neither crashes nor is overwritten`() = runBlocking<Unit> {
        stored["tok-ana"] = """{"coins":240,"lastActiveDay":"05/12/2026"}"""
        save("bob", LearnState(coins = 15))
        val store = store()
        signIn("ana")
        eventually("the load") { server.requestCount == 1 }
        store.set(LearnState(coins = 25))
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
        // The sign-in watcher survived the bad journey: the next account loads.
        auth.value = AuthState.SignedOut
        signIn("bob")
        eventually("bob's journey") { store.state.value == LearnState(coins = 15) }
    }

    @Test
    fun `a journey with fields this app doesn't know is never overwritten`() = runBlocking<Unit> {
        stored["tok-ana"] = """{"coins":240,"gems":12}"""
        val store = store()
        signIn("ana")
        eventually("the load") { server.requestCount == 1 }
        store.set(LearnState(coins = 25))
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
        assertEquals("""{"coins":240,"gems":12}""", stored["tok-ana"])
    }

    @Test
    fun `a change never goes out with the next account's token`() = runBlocking<Unit> {
        save("ana", journey)
        save("bob", LearnState(coins = 15))
        val store = store()
        signIn("ana")
        eventually("ana's journey") { store.state.value == journey }
        // Bob's session is already in the auth service; this store hasn't seen it yet.
        token = "tok-bob"
        store.set(journey.copy(coins = 999))
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
        assertEquals(LearnStateJson.encode(LearnState(coins = 15)).toString(), stored["tok-bob"])
    }

    @Test
    fun `signing in loads the account's journey and signing out clears it`() {
        save("ana", journey)
        val store = store()
        signIn("ana")
        eventually("the journey") { store.state.value == journey }
        auth.value = AuthState.SignedOut
        eventually("a clean slate") { store.state.value == LearnState() }
    }

    @Test
    fun `a change is shown at once and saved whole`() = runBlocking<Unit> {
        save("ana", journey)
        val store = store()
        signIn("ana")
        eventually("the journey") { store.state.value == journey }
        val next = LearnRules.completeLesson(journey, "Personal Finance", 2, LocalDate.of(2026, 12, 6))
        store.set(next)
        assertEquals(next, store.state.value)
        assertEquals(listOf("tok-ana" to LearnStateJson.encode(next)), puts.toList())
    }

    @Test
    fun `a new account starts empty and its first change is saved`() = runBlocking<Unit> {
        val store = store()
        signIn("new")
        eventually("the load") { server.requestCount == 1 }
        val next = LearnRules.completeLesson(store.state.value, "Personal Finance", 0, LocalDate.of(2026, 12, 6))
        store.set(next)
        assertEquals(25, store.state.value.coins)
        assertEquals(listOf("tok-new" to LearnStateJson.encode(next)), puts.toList())
    }

    @Test
    fun `a change made on the placeholder during the load never overwrites the saved journey`() = runBlocking<Unit> {
        save("ana", journey)
        loadGate = CountDownLatch(1)
        val store = store()
        signIn("ana")
        eventually("the load to start") { server.requestCount == 1 }
        // Tapped before the journey arrived: computed from the empty placeholder.
        val early = LearnRules.completeLesson(store.state.value, "Personal Finance", 0, LocalDate.of(2026, 12, 6))
        val setting = scope.launchSet(store, early)
        loadGate!!.countDown()
        setting.join()
        assertEquals(journey, store.state.value)
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
    }

    @Test
    fun `offline at sign-in, changes stay on screen unsaved until the journey loads`() = runBlocking<Unit> {
        save("ana", journey)
        offline = true
        val store = store()
        signIn("ana")
        eventually("the load attempt") { server.requestCount >= 1 }
        val offlineChange = LearnRules.completeLesson(store.state.value, "Personal Finance", 0, LocalDate.of(2026, 12, 6))
        store.set(offlineChange)
        assertEquals(offlineChange, store.state.value)
        offline = false
        // The next change retries the load; the account's journey wins.
        store.set(LearnRules.completeLesson(store.state.value, "Personal Finance", 1, LocalDate.of(2026, 12, 6)))
        assertEquals(journey, store.state.value)
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
        // From here on changes are saved.
        val next = LearnRules.completeLesson(store.state.value, "Personal Finance", 2, LocalDate.of(2026, 12, 6))
        store.set(next)
        assertEquals(listOf("tok-ana" to LearnStateJson.encode(next)), puts.toList())
    }

    @Test
    fun `a failed save is carried by the next change`() = runBlocking<Unit> {
        save("ana", journey)
        val store = store()
        signIn("ana")
        eventually("the journey") { store.state.value == journey }
        offline = true
        val first = journey.copy(coins = 265)
        store.set(first)
        assertEquals(first, store.state.value)
        offline = false
        val second = first.copy(streakDays = 6)
        store.set(second)
        assertEquals(listOf("tok-ana" to LearnStateJson.encode(second)), puts.toList())
    }

    @Test
    fun `a journey this app cannot read is never overwritten`() = runBlocking<Unit> {
        stored["tok-ana"] = """{"coins":"lots"}"""
        val store = store()
        signIn("ana")
        eventually("the load") { server.requestCount == 1 }
        store.set(LearnState(coins = 25))
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
        assertEquals("""{"coins":"lots"}""", stored["tok-ana"])
    }

    @Test
    fun `switching accounts shows the other account's journey, never a mix`() = runBlocking<Unit> {
        save("ana", journey)
        save("bob", LearnState(coins = 15))
        val store = store()
        signIn("ana")
        eventually("ana's journey") { store.state.value == journey }
        auth.value = AuthState.SignedOut
        signIn("bob")
        eventually("bob's journey") { store.state.value == LearnState(coins = 15) }
    }

    @Test
    fun `a change from a session that has ended is dropped`() = runBlocking<Unit> {
        save("ana", journey)
        val store = store()
        signIn("ana")
        eventually("ana's journey") { store.state.value == journey }
        auth.value = AuthState.SignedOut
        token = null
        eventually("a clean slate") { store.state.value == LearnState() }
        store.set(journey.copy(coins = 999))
        assertEquals(LearnState(), store.state.value)
        assertEquals(emptyList<Pair<String?, JsonObject>>(), puts.toList())
    }

    private fun CoroutineScope.launchSet(store: HttpLearnStore, state: LearnState) =
        // Undispatched: set() snapshots "not loaded yet" before this returns,
        // then suspends queued behind the load.
        launch(start = CoroutineStart.UNDISPATCHED) { store.set(state) }
}
