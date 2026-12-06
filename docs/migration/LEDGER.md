# Migration ledger

Status of the Flutter → native Kotlin port. Update after every chunk.
Statuses: `not started` → `in progress` → `ported (tests green)` → `verified (e2e + visual)` → `merged`.

## v2.1 redesign (2026-11-26) — SUPERSEDES selected parity surfaces

**Status: merged — PR #25 (`86afef3`).** JVM 235 · e2e 46/46 on CI.

The maintainer approved implementing the v2.1 artboard
(`.lavish/penny-v21-artboard.html`: 15 core screens + 6 state screens,
"implement fully") as a deliberate redesign of the Flutter-parity app.
Parity remains the reference for everything NOT touched below; the
redesign's divergences are explicit decisions recorded here.

**Retired quirks (behaviour changes, each tested in its new form):**
- Int-income TypeError wipe: income extraction is lenient (`PlanMath.income`);
  an int `0` month is simply income 0. The fake still emits int 0
  (`FakeExpenseBackendTest` keeps that wire contract pinned).
- `\$x.toStringAsFixed(2)` money labels → `Inr` (en-IN grouping, explicit
  +/− U+2212, tabular figures, lakh short forms).
- Delete-account-with-picture failure (012's mimicked storage quirk) →
  deletion completes as designed; `ProfileFlowsTest` updated accordingly.
- Four-toast save celebration + delete-picture-after-save quirk → one
  "Profile saved." banner; photo removal staged and reversible (S05 guard).
- Silent login failure → inline "Could not sign in." error.
- "Chapter 1" hard-coded quiz title + reveal-only MCQ (no scoring) →
  scored boss quiz (5 of the fake's 10 questions), saved/resumed sessions,
  +15/correct settled once, 4/5 badge, results screen.
- GitHub social button dropped (v2.1 IA: Google + Phone OTP).
- Home news carousel + 2×2 tiles dropped by the v2.1 IA (finance.json
  stays bundled; `HomeLogicTest` still pins the parser).
- Analysis screen + 5-year/4-type projection superseded by the Budget →
  50/30/20 Plan tab with the corrected 10-year SIP illustration
  (`SipIllustration`: beginning-of-month, 7% ₹29.6L / 10% ₹35.1L /
  12% ₹39.5L).

**Deleted (superseded, with their tests):** `ui/ExpenseTrackerScreen.kt`,
`ui/AnalysisTab.kt`, `AnalysisScreen.kt`, `ui/ChatbotScreen.kt`,
`ui/CourseScreens.kt`, `ui/PracticeScreens.kt`, `core/AnalysisLogic.kt`,
`core/InvestmentProjection.kt`, `core/McqState.kt` (+ `AnalysisLogicTest`,
`InvestmentProjectionTest`, `McqStateTest`, and six e2e classes replaced by
the v2.1 suites). `AndroidSpeech` moved to `ui/LearnScreens.kt`.
`DashboardFlows`, `ExpenseAggregation`, `Money`, `HomeLogic`, `LessonText`
survive (still used / still tested).

**Artboard deviations (v2.1 is self-inconsistent there):**
- Lesson reward is a flat +25 ◈ (frame 09 shows two completed lessons at
  +25; frame 10's single "+30 ◈" outlier not adopted).
- No seek slider in the lesson audio bar — Android TTS exposes no reliable
  position; the bar offers real play/stop + 0.8×–1.5× speeds instead.
- Rewards vault previews only, matching the artboard's own "No instant
  redemption" hint.

**Walkthrough UI fixes (2026-12-06, maintainer delegated the call).** The
2026-12-05 emulator walkthrough found copy that contradicted the data on
screen. Each fix is a deliberate copy/decision divergence from the artboard,
with a JVM test that fails on the old behaviour (JVM 360, e2e 72/72):

1. **Home header** (`HomeLogic.headerSub`): the artboard's "· SIP goal
   recorded" is only claimed when `sipRecorded > 0`, and then names the
   amount ("Nov 2026 · ₹17,000 SIP recorded"); otherwise the month alone.
   At ₹0 it read as a recorded goal that did not exist.
2. **Budget empty month** (`PlanMath.isIncomeOnly`): income logged with no
   expenses now says "No expenses yet in Nov 2026" and names the logged
   income. The true empty month keeps "Nothing logged for …" (the old card
   also covered the income-only case).
3. **Learn locked stops** (`LearnRules.unlockHint`): "Complete Lesson
   {completed + 1} to unlock" — the old copy printed "Lesson 0"/"Lesson 1"
   by using the completed count directly.
4. **Home learning card** (`LearnRules.nextLessonCard`): both the first-run
   and continue-learning cards derive the next lesson's number and real
   title from the live `LearnState` + course seam (`lessonTitles`); an
   unavailable seam degrades to "Lesson N". The old first-run card claimed
   "The 50/30/20 Rule · Lesson 1" while Learn's lesson 1 is "What is
   personal finance".
5. **Plurals** (`Plurals`): one is singular, zero and many are plural
   ("1 item", "0 items", "18 items") across Home, Budget, Learn, Results,
   Profile, Penny AI and the delete-account impact. `Inr.spent(0.0)` now
   prints "₹0", not "−₹0" (income-only months and empty Needs/Wants
   buckets).
6. **Plan footnote** (`PlanMath.unallocatedNote`): states the unallocated
   remainder *after* the recorded SIP / goal allocation, then the Needs and
   Wants budget remainders as separate facts. The old "X unallocated. Y
   Needs + Z Wants" read as a sum that omitted those deductions.
7. **Excluded:** the hard-coded stock price card ($387 / $133 / $129 /
   $333, only the chart is live) is a preserved Flutter quirk, not a
   walkthrough fix.

**Bundled Inter font (2026-12-06, maintainer approved the fonts queue item).**
The v2.1 artboard specifies Inter (`.lavish/penny-v21-artboard.html`); the
native app now bundles five static TTFs (400, 600, 700, 800, 900) in
`android/app/src/main/res/font/` and applies `PennyFonts` to every `PennyType`
style, every explicit `TextStyle(...)` in the UI, and `MoneyStyle` itself (so
`.merge(MoneyStyle)` money labels keep Inter and tnum). `MaterialTheme`
typography derives from `PennyType`.
The files come from the Google Fonts CSS API under the SIL Open Font License;
the licence text ships as `res/raw/inter_ofl.txt`. Flutter's three Google fonts
(DM Sans, Poppins, Darker Grotesque) are pre-v2.1 and intentionally not carried
over; the 006/007 "fonts deferred — system font" notes are superseded.
`MoneyStyle`'s `tnum` is preserved (Inter has tabular figures), and the bundled
glyph set includes ₹ (U+20B9). Verified by screenshots
(`docs/screenshots/inter-font-{home,learn}.png`); JVM 360, e2e 72/72.

**New seams a real backend must fill (fakes ship today; ASK-FIRST when
implementing for real):**
- `TransactionMeta` (per-tx day · subcategory · payment) — backend has no
  columns for these; screens degrade gracefully without it.
- `AllocationStore` (recorded SIP / goal allocations) — the 20% "Actual SIP"
  tab and unallocated math need a store.
- `LearnStore` (progress, coins, streak, badges, saved quiz sessions).
- `AuthService.requestPasswordReset/completePasswordReset/reauthenticate`
  and `UserDirectory.usernameForEmail` (email-or-username login) — new
  backend capabilities the v2.1 flows assume.
- `Connectivity` (S04 offline state) + the `com.penny.app.SET_OFFLINE`
  broadcast lever in MainActivity used by the e2e suite.
- `ChatModel.reply(question, AiContext)` now grounds replies in the
  month's numbers and can emit `Proposal` events (confirm-before-acting);
  the provider decision is still pending (015).


## Real stack: FastAPI + Postgres (maintainer decision 2026-12-05)

The maintainer chose **FastAPI + Postgres** over Firebase or Supabase. The new
API lives in `backend/penny_api/` (SQLAlchemy 2 + psycopg 3, local Postgres
via `backend/penny_api/docker-compose.yml`). The legacy Firebase app
(`backend/main.py`, `routers/`) is left untouched until every surface is
ported (superseded 2026-12-06: every surface is ported and the legacy app is
deleted — see "Legacy backend deletion" below). Existing Firestore data is NOT
migrated (no credentials in this clone); that is a separate decision if it's
ever wanted.

| Slice | Surface | Status | Notes |
|---|---|---|---|
| B1 | `/expenses` + `/income` | merged (PR #28, 479c74d) | Wire contract kept response for response; Android connects when `penny.apiUrl` is set |
| B2 | Auth + users (sign-up/login, user profile doc, delete-user cascade) | merged (PR #29, e284de7) | JWT bearer tokens, server-side login; Android `HttpAuthService` + `HttpUserDirectory` |
| B3 | TransactionMeta, AllocationStore, LearnStore | merged (PR #31, b9cb6cc) | `/meta`, `/allocations`, `/learn/me`; Android `HttpTransactionMeta`, `HttpAllocationStore`, `HttpLearnStore` |
| B4 | Penny AI chat (Gemini, server-side key) | merged (PR #32, 0c1a210) | `POST /chat`; Android `HttpChatModel` |
| B5 | Profile pictures | merged (PR #33, bb8f29c) | `/prof/{username}` + signed image links; Android `HttpProfileImages`, system photo picker, `AvatarImages` |
| B6 | Course content + MCQ question bank | merged (PR #34, 40780f4) | Legacy `/subfolder`, `/get-file`, `/generate_questions` served from files shipped with the API; Android `HttpCourseContent`, token-carrying `McqService` |
| B7 | Market data (stocks) | merged (PR #35, 13a3e55) | `/stocks/live` + `/stocks/historical` from Yahoo Finance's chart API; Android `HttpStockMarket`. Connected mode now has no fakes left |


**Status (2026-12-06): every surface the app uses is on the Penny API.**
Connected mode (`penny.apiUrl` set) has no fakes left; the demo world (blank
url) stays all-fake by design. Not done, each its own decision:
- **Data:** Firestore users and the Storage lessons are not migrated (no
  service-account key in this clone). The API serves the app's former sample
  lessons and question bank (`backend/penny_api/content/`).
- **Deployment:** the API runs locally only (uvicorn + docker Postgres); no
  hosting, no migrations tool (`create_all`), release builds have no apiUrl.
- **Auth gaps:** Google / Phone OTP say "not available yet"; password-reset
  codes are logged on the server, not emailed.
- **UI findings** from the 2026-12-05 walkthrough were fixed on 2026-12-06
  (`fix/walkthrough-ui-findings`): truthful Home header/Budget empty state,
  the "Lesson {completed+1}" fix, the Learn-derived Home lesson card, plurals
  (including "−₹0"), and the Plan footnote. The hard-coded stock price card
  remains a preserved Flutter quirk. See "Walkthrough UI fixes" above.

**Legacy backend deletion (2026-12-06, maintainer delegated the call;
deployment and email delivery explicitly out of scope for this set).**
- Deleted the legacy Firebase app: `backend/main.py`, `news_api.py`,
  `requirements.txt`, `Dockerfile`, `render.yaml`, `.dockerignore`, `.DS_Store`,
  `env.example`, `README.md`, `backend/database/`, `backend/schema/` and
  `backend/routers/` (25 tracked files, including the PDF). Git history
  preserves every one. Nothing under `backend/penny_api/` imported those
  modules, so this was a pure removal, not a migration.
- Removed the `backend-check` CI job (it only ran `compileall` over the legacy
  tree) and dropped it from `ci-ok`'s `needs`. The `changes` backend filter
  stays because `penny-api-tests` still uses it.
- Still pending, each blocked on credentials/config not in this clone or on a
  separate decision: Firestore user / Storage lesson data migration; Google /
  Phone sign-in; deployment/hosting (plus a migrations tool instead of
  `create_all`, and a release-build apiUrl); emailing password-reset codes
  (dev logs them on the server). The `ConnectedProfilePictureE2eTest` teardown
  flake is the next slice.

**B1 decisions:**
- **Contract preserved.** Paths, bodies, status codes, `"404: …"` details sent
  as 400, float/int spelling, truthy filters, lying-200 delete, PUT-income
  adds via a query param. Pinned by `backend/penny_api/tests` (29 tests,
  run on SQLite and Postgres, plus 2 Postgres-only concurrency tests). The existing Kotlin `ExpenseService` works
  unchanged.
- **Divergence: unexpected errors are 500.** The legacy blanket `except`
  re-raised every exception, including internal ones, as 400 echoing
  `str(e)`. Clients treat any non-200 the same way.
- **Key order matches dict semantics.** Each row stores when its year,
  month and category keys were created, so a key keeps its place while it
  has rows, even after its earliest row is deleted or moved. A key that
  empties and returns is appended at the end. Pinned with raw-text tests.
- **Divergence: non-finite amounts are refused** (422, NaN/±Infinity in
  bodies and in the PUT-income query). The legacy API stored them and then
  every GET for that user failed. Unreachable from the Android client
  (kotlinx refuses to encode non-finite).
- **Concurrency:** the first-write document marker and income adds are
  atomic upserts (`ON CONFLICT`). Concurrent first writes all land, pinned
  by Postgres-only tests. Years are 64-bit.
- **Dropped legacy failure modes** that came from Firestore document
  sharing, not from the contract: the POST KeyError on a month without
  `categories`, and the GET /income crash on livestock's `"user"` sibling.
- `penny.apiUrl` applies to **debug builds only** (release is always blank,
  so all-fake) and must be an http(s) URL. Gradle and `PennyServices.connected`
  both reject anything else at build/start time.
- **Bug fix (Android): the DELETE query is now encoded.** The raw
  interpolation (`expense_service.dart:156`, kept as a 002 quirk) split on
  the `&` in v2.1 category names ("Food & Dining", "Rent & Utilities",
  "Transport & Metro"). Every delete failed with `404: Category not found.`,
  and "Expense saved · Undo" silently did nothing (it deletes and swallows
  the error). Found by the live run against Postgres; the fakes never
  build URLs. `ExpenseUrls.deleteExpense` now uses
  `encodeQueryComponent` for month/category/name. The 002 goldens were rewritten to
  the new behaviour. PUT/GET month stay raw (English month names only).
- **Bug fix (Android): `ExpenseService` is main-safe.** Screens call it
  from Compose (main dispatcher), and it read response bodies on the
  caller's thread. A body still arriving threw `NetworkOnMainThreadException`,
  which the screens swallowed as "no data" (the category sheet showed
  0 transactions against the real API). It's timing-dependent and invisible
  on fakes. The body is now read on OkHttp's callback thread. Pinned by the
  instrumented `ExpenseServiceMainThreadTest` (throttled MockWebServer body),
  which failed before the fix. `McqService` had the same pattern; fixed in
  B6 (see B6 decisions).
- **Debug-only cleartext** to 10.0.2.2/localhost/127.0.0.1
  (`src/debug` network security config). Release stays HTTPS-only.
- Connected mode keeps every other seam on the demo world's fakes (sign in
  as demo@penny.app / penny123 → username `demo`). It seeds nothing locally,
  so TransactionMeta (day, subcategory, payment) is lost on restart until B3
  (now ported, see below).

**B2 decisions** (maintainer, 2026-12-05: JWT tokens, server-side login,
dev reset codes logged on the server, Google/Phone "not available yet"):
- **Tokens:** HS256 JWT `{sub: uid, ver, iat, exp}` (30 days), signed with
  `PENNY_JWT_SECRET` (required, at least 32 chars). Each request checks `ver`
  against `users.token_version`. A password change, reset or account
  deletion bumps it, revoking every older token. Plain sign-out is
  client-side (the token stays valid until it expires), like Firebase.
  Passwords use stdlib scrypt.
- **Ownership:** `/expenses`, `/income` and `/onboarding/{user_id}` answer
  only the account bound to that username (403 otherwise). The legacy API
  trusted `user_id` from the URL.
- **Divergence: no public profile reads.** The legacy `GET /onboarding/{u}`
  was public, and the app used it to turn an email into a username before
  signing in (and to check availability). Login now takes the identifier
  as typed (`/auth/login`: `@` → email, case-insensitive; otherwise the
  username, case-sensitive). Availability is `GET /usernames/{u}`
  (`{available}` only). Login checks a dummy hash for unknown
  accounts, so its timing doesn't reveal whether an account exists.
- **Onboarding** `POST /onboarding/{u}` binds the username to the caller
  (409 `username-taken` / `account-has-username`; a lost race is also a
  409, not a 500). It also creates the profile with 0 coins and the empty
  expenses doc the legacy one created. The claims endpoints keep their
  paths and bodies but act only on the caller's uid.
- **Password reset:** 6-digit code, 10-minute TTL, a new request
  supersedes old codes, 5 wrong tries burn the pending codes. Success
  revokes every session. `{sent}` keeps the fake's "no such account →
  false" shape (an account-existence oracle, as the Firebase-era screen
  already showed; "Needs your eye").
- **Android:** `HttpAuthService` (session in `noBackupFilesDir`, because
  allowBackup=true; a stored session signs in at launch without the
  network; a 401 on `/auth/me` signs out; offline keeps the cached claims)
  and `HttpUserDirectory`. Every Penny API call carries the bearer token.
  `AuthFlows.signIn` takes the server path for a `ServerSideLogin` auth and
  the v1 lookup path for the fakes. Reset screens report transport errors
  ("Couldn't reach Penny…").
- **Bug fix (Android, login):** signing in flips the root to Home, which
  disposed the login screen and cancelled its coroutine mid-flow. On a
  real network the claims read lost the race, so the prefs were never
  saved and a username-less account was never sent to onboarding. A Dart
  future outlived its widget. The rest of the flow now runs
  `NonCancellable` on `Dispatchers.Main`. Pinned by
  `ConnectedAuthE2eTest` with a 400 ms `/auth/me` (it failed before the
  fix).
- **Bug fix (Android, all Penny API calls):** retries are off (parity; a
  resent POST /expenses appends twice), but OkHttp kept idle connections
  for 5 minutes against uvicorn's 5 s keep-alive. The first request after a
  pause went out on a dead socket and failed without reaching the server
  (live: "Could not sign in" with the right password and nothing in the
  server log; the same failure hits B1 writes). `pennyHttpClient()` keeps
  retries off and drops idle connections after 4 s. Pinned by
  `PennyHttpClientTest`. A production proxy with a shorter keep-alive
  than 4 s would need this revisited.
- **Review fixes (PR #29, OpenCode):** reset completion and password
  change lock the account row (the attempt counter and `token_version`
  were racy read-modify-writes; a losing concurrent password change now
  gets 401). Per-user rows have deferred FKs to the account with
  `ON DELETE CASCADE`, so a write racing account deletion can't leave rows
  for the next owner of the username (it gets 401). Reset codes are
  stored as HMAC digests keyed from the server secret. `/usernames` and
  the Android client refuse names onboarding would refuse, before an
  account is created. A sign-up availability check that throws is a
  failed sign-up, not a crash. A retried account deletion gets past an
  already-deleted profile (404 counts as done). Late answers for an old
  token no longer clobber a newer session. Login clears the previous
  account's prefs. Each has a test that failed before the fix (race tests
  use a barrier).
  Round 2: data routes share-lock the account row (row first, then its
  data rows, the same order as deletion), so an edit racing a deletion
  waits and gets 401 instead of a StaleDataError 500. A mutation that finds
  its account already deleted is a 401. The FK → 401 handler matches only
  the named owner FKs and logs a warning. SQLite enforces the FKs too
  (`PRAGMA foreign_keys`). "." and ".." are never usernames, and onboarding
  checks the rule before asking the server. The mid-request deletion tests
  are deterministic: they hold the row lock and delete while the request
  waits. Round 3 (GREEN, Lows taken): reads take no account lock (a slow
  download must not block a deletion), onboarding and the claims setters
  lock the account like every other mutation, and SQLite FK failures map
  to 401 as on Postgres.
- **Recent login for destructive routes** (maintainer delegated the call,
  2026-12-05): `DELETE /auth/me` and `DELETE /onboarding/{u}` need a token
  issued in the last 5 minutes (403 `requires-recent-login`, Firebase's
  rule and text). Every token is minted at an authentication, so `iat` is
  the auth time. `/auth/reauthenticate` now also returns a fresh token,
  which `HttpAuthService` keeps; the delete modal already reauthenticated
  first, so the app's flow is unchanged. A stolen token can no longer wipe
  an account. Accepted scope (Firebase's model too): editing data,
  including deleting single expenses, needs only a valid token.
- **Bug fix (Android, delete modal):** it ignored `deleteAccount`'s
  Outcome and closed as if the deletion had worked. The decision now lives
  in `ProfileFlows.confirmDeletion` (WrongPassword / Deleted / Failed),
  pinned by JVM tests.
- **Deployment checklist** (decided: before any public deployment, not
  now; nothing is deployed): rate limiting on login, sign-up and reset;
  secret management and rotation for `PENNY_JWT_SECRET`; Alembic
  migrations (`create_all` until then; there is no production data); real
  email delivery for reset codes; TLS and proxy keep-alive of at least 4 s
  (`pennyHttpClient`).
- **CI runs the Penny API tests** (maintainer delegated, 2026-12-05): the
  `penny-api-tests` job runs the whole suite on SQLite and a Postgres 16
  service, and `ci-ok` requires it.
- **Kept as decided** (maintainer delegated, 2026-12-05): `{sent:false}`
  for an unknown reset email (the v2.1 screen design asks for it), the
  debug-only cleartext overlay, and the B1 DELETE-encoding fix.
  Username-less accounts can't delete themselves from the app
  (`ProfileFlows` needs a username; this only happens after an interrupted
  sign-up, and login now sends them to onboarding).
- **Not yet ported** (still fakes in connected mode): profile pictures,
  market. (B3 below ports TransactionMeta, allocations and learning
  progress; B4 ports chat; B5 profile pictures; B6 course content and MCQ; B7 market data.) Firestore users are not migrated.

**B3 decisions** (maintainer delegated, 2026-12-05: "take the best
decision"). New behaviour throughout; the Flutter app and legacy API had
none of it, so there is no wire contract to keep:
- **Transaction details** (`GET /meta/{user}?year&month`, `PUT
  /meta/{user}`): one row per (year, month, category, name), upserted, so
  the last write wins. Keyed by name, like the legacy ledger's own
  identity. **Kept from the fake:** deleting an expense leaves its details
  behind (re-adding the same name in that month shows them again). The
  Android client fetches a month once and serves every row from memory
  (screens ask per row). A failed read shows no details, and a failed write
  keeps the session copy. Neither throws: the expense itself is already
  saved, so "Could not save" would be false.
- **Allocations** (`GET`/`POST /allocations/{user}`): appended, returned in
  recording order; kind is SIP or GOAL; amounts must be finite. A failed
  read shows none, as the screens already treat a failed expense read.
  Recording **throws**, and Penny AI's confirmation card now handles that:
  it stays open with "Could not record the allocation…" and can be
  retried. A second tap while recording does nothing (previously it could
  record twice), and Cancel is ignored mid-record. Logic in `ChatLogic`
  (`startRecording` / `recorded` / `recordFailed` / `cancel`), JVM-tested.
- **Learning journey** (`GET`/`PUT /learn/me`): the whole `LearnState` as
  JSON, keyed by account (uid), capped at 64 KiB. The rules stay in the app
  (`LearnRules`); the server keeps the latest copy. Last save wins across
  devices. **Connected mode no longer shows the demo journey:** a new account
  starts at 0 coins. The client never saves over progress it hasn't
  loaded. A change made before the journey arrives (offline at sign-in,
  or a tap during the load) stays on screen but is not saved; the next
  change retries the load, and the saved journey wins. A journey this app
  can't read (for example, a newer format) is never overwritten.
- **Deletion:** `DELETE /onboarding` and `DELETE /auth/me` remove all
  three. Rows carry owner FKs (cascade), and writes share-lock the account
  like B2's data routes. Years are limited to 1–9999 on these routes.
- **Review fixes (PR #31, OpenCode round 1):**
  - The stored journey is decoded strictly, and any failure (including a
    malformed date, which used to escape and kill the sign-in watcher)
    makes it unreadable, so it is never overwritten. Unknown fields count
    as unreadable rather than as an empty journey.
  - Learn requests use the auth service's (uid, token) pair read
    together, and only for the account whose journey is shown, so a token
    that already belongs to the next account never carries the previous
    journey.
  - `/learn/me` refuses NaN/Infinity with 422 (Postgres JSONB gave a 500)
    and caps UTF-8 bytes, not escaped ASCII.
  - Proposal cards carry an id, so two identical proposals are two cards.
  - The confirm handler rethrows cancellation.
- **Bug fix (B2, found by the intermittent e2e failure):** Profile loads the
  username asynchronously, so a Delete tapped before it arrived passed `""`.
  `DELETE /onboarding/` 404'd, which `deleteUser` counts as "already gone",
  and the flow went on to delete the claims and the account. Now
  `ProfileFlows.deleteAccount` treats an empty username as no username,
  and `HttpUserDirectory.deleteUser` never sends an invalid one (JVM tests
  fail without either fix). The modal's post-deletion navigation runs on
  Main, like the B2 login fix. `ConnectedAuthE2eTest` waits for the
  username to show before tapping Delete, as a user would.

**B4 decisions** (maintainer, 2026-12-05: "i have put a free gemini key in
.env … port it as well"; the rest delegated). This settles 015's provider
question: **the Gemini key lives only on the server** (`GEMINI_API_KEY`),
never in the app, unlike the Flutter page that bundled it:
- **Contract** (`POST /chat`, signed in): `{question, context, history}` →
  `{parts, proposal}`. `context` is the screen's `AiContext` snapshot (the
  figures the canned fake already used), so the server needs no extra
  reads and the answer is grounded in exactly what the user sees. `history`
  is the thread so far, oldest first, at most 10 turns client-side (20
  server-side), 4000 characters a turn (`ChatLogic.historyFor`: open action
  cards and blank bubbles are left out; a decided card's outcome is kept).
  The question is 1–2000 characters; every figure must be finite (422).
- **Model:** `gemini-3.5-flash-lite` by default (`PENNY_GEMINI_MODEL`
  overrides; gemini-2.5-flash is not offered to new keys). JSON mode with a
  response schema `{reply, proposal: {amount} | null}`, temperature 0.4.
  The system prompt carries the snapshot with figures written exactly as
  the app writes them (`_inr` = `Inr.plain`: half-up to paise, en-IN
  grouping, U+2212 minus), ≤ 120 words, informational-not-advice, and may
  propose only when the user asks to move money into the emergency fund.
- **Proposals are policed on the server:** a finite number (not a bool),
  rounded to whole rupees, > 0 and ≤ the snapshot's unallocated cash
  (floored), target always "Emergency Fund goal"; anything else drops the
  proposal and keeps the text. The app drops any proposal it can't read
  too, and it still needs the user's Confirm (B3's recording flow).
- **Failures:** no key → 503 `chat-unavailable`; Gemini 429 → 503
  `chat-busy`; other provider errors, timeouts (40 s), empty or truncated
  JSON → 502 `chat-failed`; a blocked prompt or SAFETY stop → 200 with a
  fixed polite refusal; non-JSON text is shown with no proposal; thought
  parts are skipped. Per-account limit of 20 questions a minute (429
  `chat-rate-limited`, in memory, per process). On Android every failure
  throws (`ChatUnavailable` / `IOException`) into the screen's existing
  Retry notice; the read timeout is 45 s.
- **Not streamed:** the answer arrives whole as one text event; S06's
  pending bubble covers the wait (about 1–4 s live).
- **Privacy:** the month snapshot (income, spending totals, plan figures,
  no transaction names) and the thread are sent to Google's Gemini API.
- **Kept:** the demo build (no `penny.apiUrl`) still uses `FakeChatModel`;
  the screen's Retry still re-sends the last message as a new bubble (015).
- **Review fixes (PR #32, OpenCode round 1, all Low):**
  - `_inr` works at any finite magnitude: the 28-digit Decimal context made
    every chat 502 once a figure reached ₹10²⁶.
  - The app checks the server's rules on a proposal again (target
    "Emergency Fund goal", at most the snapshot's whole unallocated rupees).
  - A JSON answer with a blank reply is a 502, not raw JSON shown as text.

**B5 decisions** (maintainer delegated, 2026-12-05: "start with next set of
backend migration"). Replaces the legacy `/prof` routes on Firebase Storage:
- **Kept:** `GET /prof/{username}` → `{"url": …}` (null without a picture),
  a link that expires (Storage signed URLs lasted 1 hour); `DELETE` answers
  200 with "Profile picture deleted successfully" or "No profile picture
  found", which the app counts as done.
- **Changed:**
  - Every route is the caller's own username (the legacy routes took
    anyone's).
  - `PUT` takes the image itself as the body instead of a multipart form
    (no new server dependency; the native app is the only client). The
    type comes from the magic bytes (JPEG, PNG, GIF, WebP), never the
    header; anything else is 415, and over 1 MiB is 413, checked while
    streaming. Concurrent uploads upsert, so the last one wins and there
    is never a 500.
  - The legacy onboarding upload (`POST /prof`) is not ported: the native
    app never calls it.
- **Links:** `GET /prof/{username}/image?v&exp&sig` needs no token (Coil
  sends none) but an HMAC signature, keyed from `PENNY_JWT_SECRET`, over
  the username, the picture's random version and the expiry. Links last
  until the end of the next hour, so the same link holds all hour and
  Coil's cache works. Replacing or removing a picture retires its links
  (the version changes), and so does deleting the account: whoever claims
  the username next never shows through an old link.
- **Storage:** Postgres (`profile_pictures`, an owner FK with cascade), and
  `DELETE /onboarding` removes it too. An avatar is tens of KB.
- **Android:**
  - `HttpProfileImages` implements the seam: an unknown username makes no
    request; a link the screens can't use throws, so they show initials.
  - Edit Profile's "Change Photo" now opens the **system photo picker**
    (no permission needed). Before this it did nothing outside tests:
    nothing was ever wired.
  - `AvatarImages` turns the pick into an upright JPEG of at most 640 px
    (EXIF rotation applied) before upload; live, a 300 KB photo became
    34 KB.
- **Bug fix: Save on Edit Profile** (`ProfileExtras.save`, JVM-tested).
  An exception from the profile update or the photo upload used to escape
  the click handler and crash the app, and a refused update still showed
  "Saved". Now it stays on the form with "Could not save your changes…"
  or "Your details were saved, but the photo was not…", and Save can be
  retried. The result is handled on Main (the connected e2e caught the
  same off-main navigation as B2/B3).
- **Review fix (PR #33, OpenCode round 1, Low):** a `Content-Length` of
  non-ASCII digits ("²") or thousands of digits made `int()` raise (500);
  only ASCII digit strings are parsed now, and an absurdly long one is 413.
- **Bug fix (found by a CI flake on PR #33):** Penny AI dropped a question
  sent before the month's snapshot had loaded (`context ?: return`). When
  connected, loading takes several API calls, so a quick tap on a chip did
  nothing, and `ConnectedChatE2eTest` timed out on a cold CI emulator. The
  question now shows as pending and waits for the snapshot. Pinned by
  `AiE2eTest.aQuestionSentWhileTheMonthIsStillLoadingIsAnsweredOnceItLoads`,
  which holds the expense load until after the send and fails without the
  fix.
  The wait is bounded (15 s, `CONTEXT_WAIT_MS`): a month that never loads
  ends in the Retry notice instead of an endless "thinking" (OpenCode
  review; pinned by `aQuestionWaitingForAMonthThatNeverLoadsOffersRetry`).
- **CI flake fix (2026-12-06): `ConnectedProfilePictureE2eTest` teardown.**
  The `@After` `server.shutdown()` ran inside the compose rule's statement, so
  the test activity — and Coil's in-flight signed-link image load over OkHttp —
  was still alive while MockWebServer waited for its queue to drain ("Gave up
  waiting for queue to shut down"). Observed on PR #37 attempt 1 and PR #38
  attempt 1; both passed on the retry. Shutdown now runs from an outer
  `RuleChain` rule whose `finally` executes only after the inner compose rule
  has closed its activity, with a lateinit guard for setup failures. No
  assertion, sleep, retry or exception swallowing changed. Three consecutive
  local runs pass; cold CI runs are the real evidence for a flake fix.

**B6 decisions** (maintainer, 2026-12-05: "just keep the old course content
for now and mcq question and start that migration"). Replaces the legacy
`routers/file.py` (lessons in Firebase Storage `content/`) and
`routers/questionGen.py` (questions generated by Gemini per request):
- **Content:** the lessons and question bank the app has shown so far
  (`FakeCourseContent.SAMPLE` + `lessonMarkdown`, `FakeMcqBackend.SAMPLE`),
  exported unchanged to `backend/penny_api/content/`: `courses/{unit}/{file}.md`
  (the bucket's own layout, so the real lessons drop in once exported; the
  bucket needs the service-account key, which this repo does not have) and
  `questions.json`. Read-only and the same for everyone, so files shipped
  with the API rather than Postgres rows; read once at startup.
- **Kept:** `GET /subfolder` → `{"title": [unit, …]}`; `GET /get-file/{unit}/{file}`
  → `{"content": markdown}`; `GET /generate_questions/{chapter}` →
  `{display: {question_1: {question, options, ans, hint}, …}}`, unknown
  chapter → 400 `{"detail":"Invalid chapter"}`, `num_question` ignored.
- **Changed:**
  - Every route needs a signed-in token (B2 convention); the app sends it.
  - A missing lesson is 404 "File not found" (the legacy blob download
    raised, a 500). Unit and file names must be one plain path segment
    (`[A-Za-z0-9_-]{1,80}`), checked on both sides; nothing else is read.
  - The unit list is sorted and never contains "" (a Python set before;
    the app sorts it anyway and drops empties).
  - Questions come from the bank, not Gemini: no generation, no per-request
    cost, the same questions every time (as the app had on its fakes).
- **New:** `GET /get-file/{unit}/titles` → `{"titles": [...]}`, the v2.1
  Learn path's lesson titles (the fake already answered it), taken from each
  lesson's first heading minus `Lesson N:`.
- **Android:** `HttpCourseContent`: `subfolders()` never throws (the Learn
  screens call it unguarded; Flutter's rule is that any failure is an empty
  list); `file()` throws `CourseContentException` on anything but a 200 JSON
  object, so the lesson page shows "Failed to load content". `McqService`
  sends the token and keeps its Dart-rendered error messages.
- **Bug fix (Android): `McqService` is main-safe** (the B1 note). It read the
  body on the caller's thread; the quiz calls it from Compose. It now uses
  the shared `send`. Pinned by the instrumented `ContentMainThreadTest`
  (throttled body on `Dispatchers.Main`), which threw
  `NetworkOnMainThreadException` with the old service.
- **Review fixes (PR #34, OpenCode round 1, two Lows):**
  - A lesson file that isn't UTF-8, a malformed question bank or chapter,
    or a lesson named with non-ASCII digits ("4_²") is skipped and logged
    at startup. Before, it stopped the whole API from starting, or made
    `/titles` 500.
  - `McqService` rethrows cancellation (a left quiz screen) instead of
    reporting it as "Failed to load questions".
- **Live (emulator → uvicorn → Postgres):** Learn showed the three units and
  every unit's titles from the API, lesson 2 opened with its text from
  `/get-file/1_personal_finance/1_2`, and the Boss Quiz loaded
  `/generate_questions/introduction_to_personal_finance` and graded
  answer B correct (+15 ◈).

**B7 decisions** (maintainer, 2026-12-05: "go ahead and do the migration").
Replaces the legacy `routers/livestock.py` market routes:
- **Data source: still Yahoo Finance.** yfinance wraps Yahoo's chart API;
  the Penny API calls that API directly with httpx (already a dependency)
  instead of adding yfinance + pandas. No key; only the ticker and dates
  leave the server. Unofficial API, as yfinance always was: if Yahoo
  changes it, the stock chart stops updating (502) and nothing else breaks.
- **Kept:** `GET /stocks/live?ticker` (the latest session's minute bars,
  yfinance `period="1d", interval="1m"`) and `GET /stocks/historical?ticker&
  start_date&end_date` (daily bars, `end` exclusive, split/dividend-adjusted
  like yfinance's `auto_adjust`, `Dividends`/`Stock Splits` from Yahoo's
  events), both in the legacy `to_dict(orient="index")` shape: exchange-local
  `"YYYY-MM-DD HH:MM:SS"` keys in order, daily bars at midnight of the
  exchange's date, prices always JSON floats (the app refuses an int Close),
  an unknown or impossible ticker `{}`.
- **Changed:**
  - A signed-in token is required (B2 convention).
  - A bad date is 400 `invalid-date` (strptime raised, a 500); dates must be
    ASCII and between 1970 and 2100. A missing `start_date` means yesterday
    through now, as the legacy code intended (it crashed on its own
    `end_date` datetime).
  - A bar without a close is left out (NaN broke the legacy JSON encoding).
  - Yahoo unreachable or malformed → 502 `market-unavailable` (yfinance
    printed the error and answered `{}`); the app keeps its chart either way.
  - Answers are cached (live 1 min, historical 15 min, shared by everyone)
    and each account may ask 60 times a minute (429 `market-rate-limited`),
    so the API is not an open proxy to Yahoo. `PENNY_MARKET_DATA=off` → 503.
  - Tests never reach Yahoo: conftest's app has an offline market.
- **Not ported:** `/stocks/buy`, `/stocks/sell` (they never worked: KeyError
  on `finances['user']`; Flutter and the native app trade locally) and the
  `get-stock` centralcharts scraper (unused).
- **Android:** `HttpStockMarket`, main-safe through the shared `send`
  (pinned by `StockMarketMainThreadTest`), query values encoded (`^NSEI` →
  `%5ENSEI`; Flutter sent them raw). The price card stays hard-coded
  ($387, …): a Flutter quirk the parity port keeps; only the chart is live.
- **Review (PR #35, OpenCode round 1, two Lows):**
  - A historical span over ten years is 400 `range-too-long`, refused
    before asking Yahoo (1970..2100 built and cached a huge answer). The
    app's widest range is 3Y.
  - Round 2: the cache is also bounded by bars held (50,000, about 50 MB),
    not only by entries (512 ten-year answers could hold a GB).
  - Accepted, not changed: on a DST fall-back day the repeated wall-clock
    hour's minute keys would collide. The legacy yfinance `strftime` keys
    did the same, the app parses exactly this key format, and no exchange
    the app shows trades in that hour (regular session only; NSE has no DST).
- **Live (emulator → uvicorn → Yahoo):** the Market page charted AAPL's 391
  real minute bars of the last session and a year of daily closes on 1Y;
  ^NSEI's week came back on IST dates; an unknown symbol answered `{}`.

## Feature parity

| Feature | Flutter source (`mobile/lib/`) | Native status | Chunk / PR | Notes |
|---|---|---|---|---|
| Budget split + investment projection math | `Pages/expenseTracker/income_analysis.dart:120-155` | merged | 001 / PR #10 (c758ebf) | Quirks preserved: 7 rates / 4 used (incl. duplicate 0.10 dead tail); iterative compounding (raw-bits locked); unguarded inputs (neg/NaN/Inf/±0.0/underflow tested); 21 JVM tests + 1 e2e |
| Analysis screen (real data, charts) | `Pages/expenseTracker/income_analysis.dart` | verified on FAKES (e2e + visual) | 001 + 013 | `AnalysisLogic` + `AnalysisTab`; int-income quirk wipes the expenses here (one try) |
| Expense/income API client + DTOs | `Pages/expenseTracker/expense_service.dart` (pure Dart, 164 lines) | merged | 002 / PR #11 (3d30b01) | Backend quirks mirrored exactly; 45 new JVM tests (URL/JSON/MockWebServer contract); decisions in quirks section |
| Expense dashboard (CRUD, pie, month/year) | `Pages/expenseTracker/expense_dashboard.dart` | verified on FAKES (e2e + visual) | 005 + 009 | `ExpenseAggregation` (categories, subtotal-then-accumulate total, partial-total-on-throw, income int quirk, bar flex) + `ExpenseDashboardText`; carry-forwards in 005 log |
| Practice MCQ models + per-question reveal (NO scoring exists in Flutter) | `Pages/practice/mcqpage.dart`, `list_of_modules.dart` | verified on FAKES (e2e + visual); questions on the Penny API (B6) | 003 / PR #12 (14dff35) + 011, B6 | "Grading" = reveal-only; score/results would be NEW behaviour (separate ledger row if ever wanted). Backend ignores `num_question` (never worked: old param was plural) |
| Course module list + sorting | `Pages/coursePage/course_page.dart` (+ learning_page, lesson_page) | verified on FAKES (e2e + visual); content on the Penny API (B6) | 004 / PR #13 (34d8503), B6 | `CourseText`: filter-empty + numeric-prefix sort, `capitalize`, display names, lesson title/file name; Dart string semantics in `DartText`. Screen carry-forwards in 004 log |
| Lesson markdown + TTS cleaner | `Pages/coursePage/lesson_page.dart:53-66` | merged | 004 / PR #13 (34d8503) | `LessonText.cleanMarkdownText`; 112 Dart-executed goldens; Dart `\s`/`.`/multiline-`^`/trim sets reproduced exactly |
| Auth (login/signup/onboarding) | `Services/auth.dart`, `Pages/login/*`, `Pages/home/onboarding_page.dart` | verified on FAKES (e2e + visual) | 007 | Screens + `AuthFlows` on `FakeAuthService` / `FakeUserDirectory` / `InMemoryUserPrefs`; real auth stack pending maintainer decision; image upload not mimicked |
| Home (greeting, news carousel, grid) | `Pages/home/home.dart` | verified on FAKES (e2e + visual) | 008 | `HomeLogic` + `HomeScreen`; news = bundled `finance.json` (20 articles, 20 pages); avatar via `ProfileImages` seam (fake: no pictures) |
| Chatbot (Gemini) | `Pages/chatbot/chatbot_page.dart` | verified on FAKES (e2e + visual); connected to Gemini via the Penny API (B4) | 015, B4 | `ChatLogic` + `PennyAiScreen` on a `ChatModel` seam; `HttpChatModel` → `POST /chat` with the key server-side (Flutter bundled it in the app) |
| Stock emulator | `Pages/stocks/stock_profile.dart` | verified on FAKES (e2e + visual); market data on the Penny API (B7) | 014, B7 | `StockLogic` + `StockScreen`; local-only trading kept; market = `StockMarket` seam: the synthetic fake in the demo world, `HttpStockMarket` (Yahoo Finance via the Penny API) when connected |
| Profile settings / edit profile | `Pages/home/profile_settings.dart`, `edit_profile.dart` | verified on FAKES (e2e + visual); pictures on the Penny API (B5) | 012, B5 | `ProfileFlows` + screens; picture via system photo picker → `ProfileImages` PUT/DELETE; Firebase error texts mimicked (unverified) |

## Service mimicry (maintainer decision 2026-11-17)

The backend/auth stack is undecided (Firebase or something else). Until it is
chosen, screens depend on **interfaces** (`PennyServices`) and the app ships
with in-memory **fakes that mimic the current services' verified semantics**
(backend quirks above, Firebase auth rules). Fakes are NEW behaviour, not
parity: no persistence across process death, no network, no latency. Each
screen slice adds its seam + fake; the real HTTP clients from 002/003 stay as
alternative implementations. Swapping stacks later = implementing the
interfaces, not touching screens. Auth flows remain ask-first for any REAL
implementation.

## Backend quirks to respect (or explicitly decide to fix)

- `PUT /income/{user}/{year}/{month}` takes `amount` as a **query param**; the Flutter app sends JSON (→ 422). Flutter never uses it; `POST /income` **adds to** existing income. **Verified in-process (002):** PUT also ADDS (never sets) and 400s ("404: Finance document not found.") when the doc is absent; all handler 404s are re-raised as **400** `{"detail":"404: …"}` by blanket excepts; `?year=0`/`?month=` treated as absent (truthiness); month-without-year ignored on both GETs; DELETE by name removes ALL duplicates and returns a **lying 200** for unknown names, cascading empty category→month→year keys; POST into a month lacking `categories` leaks KeyError as 400 `{"detail":"'categories'"}`; unfiltered GET /income breaks (400) if `finances` holds livestock's `"user"` sibling; responses compact UTF-8 JSON, no charset; key order = Firestore order (do not sort).
- `/stocks/buy` and `/stocks/sell` raise KeyError (`finances['user']` doesn't exist). Flutter trades locally only.
- `/generate_questions` ignores `num_question`, always 10. **Verified (003):** param was removed in 8a4a27f and even before that the signature was plural `num_questions`, so the client's singular param NEVER worked; "10" is prompt intent, not enforced — `[]` → 200 with zero questions; option count and `ans` format unvalidated (lowercase/full-text `ans` → no option ever green); invalid chapter → **400** `{"detail":"Invalid chapter"}` (not 422); any parse/generation failure → **500** `{"detail":"Failed to generate questions"}` (narrow fence stripping: bare ``` or CRLF or preamble → 500); top-level key is the chapter DISPLAY name (client ignores it, takes values.first); keys `question_1..N` 1-based unpadded; **import-time `generate_content("Test")` re-raises → retired model/key kills the WHOLE backend boot**, not just MCQ.
- No auth on any endpoint; `user_id` trusted from URL. `POST /set-custom-claims` is unauthenticated.
- `google-generativeai` + gemini-1.5 models are retired; backend needs a model migration before chatbot/MCQ slices can work end-to-end.
- Root `render.yaml` is misconfigured; `backend/render.yaml` is the real one.
- **Int-income TypeError (DECIDED 2026-11-17: PRESERVE):** Dart assigns
  JSON income (dynamic) to a `double` field; an integer payload (backend returns
  int `0` for months with no income entry, `expenseTracker.py:229,236`) throws
  TypeError, caught at `income_analysis.dart:110-117` → income 0.0 **and expenses
  wiped** → "No data available" even when expenses exist. A Kotlin DTO coercing
  `0 → 0.0` would visibly diverge (pies rendered). Maintainer chose PRESERVE:
  002's DTO keeps income as raw JSON (no coercion); an int income reproduces
  the TypeError→catch path (income 0, expenses wiped) in the analysis slice.
  A fix remains possible as its own explicit chunk.
  **Blast radius is per-screen** (verified): analysis loads income+expenses in
  ONE try → both wiped; dashboard loads income in its OWN try
  (`expense_dashboard.dart:127-144`) → only income zeroed, pies stay.
  Trigger: year key exists in `finances` AND requested month absent (or stored
  int). Absent year → `{}` → `?? 0.0`, no throw. Stored `0.0` → double, no throw.
  **Screen slices MUST discriminate via primitive.content/longOrNull, never
  JsonPrimitive.double** (parses "0"→0.0 silently, quirk would vanish).
- **002 decisions (maintainer, 2026-11-17):** INTERNET manifest permission
  approved; int-income quirk preserved (above); **UTF-8 body decoding FIX**
  (Dart http 1.2.2 latin1 fallback mangles non-ASCII on read and writes the
  mangled name back on edit — verified live: "Café"→"CafÃ©"; explicit
  divergence); **OkHttp default timeouts kept** (Dart hangs forever; explicit
  divergence). Orchestrator: OkHttp + kotlinx.serialization + MockWebServer;
  `retryOnConnectionFailure(false)` = parity (Dart never retries; a retried
  POST /expenses would duplicate, backend appends).
- **002 carry-forwards for screen slices:** snackbars render Dart `$e` =
  "Exception: Failed to …: <body>" (DOUBLED prefix, expense_dashboard.dart:397,
  428,633) — build snackbar text accordingly; month must be initialised to the
  English name BEFORE the first request (field initialisers "01"/"11" are dead
  code, overwritten in initState); dashboard reads amounts `as num` (ints OK)
  while analysis `as double` (ints throw) — per-screen extraction semantics.
- **Accepted tolerance divergences (002, unreachable via backend):** double
  spelling outside [1e-3,1e7) (Java 1.0E7 vs Dart 10000000.0 / 1e-7; same IEEE
  value, Pydantic identical); kotlinx lexer accepts NaN/Infinity literals where
  Dart jsonDecode throws (backend 500s on non-finite before serialising);
  DELETE sends Content-Length: 0 (Dart none) — cosmetic.
- **003 carry-forwards for the practice screen slice:** AppBar title is
  hard-coded "Chapter 1" for every chapter (mcqpage.dart:155) — parity default
  reproduce, fix only as explicit decision; zero-question 200 payload crashes
  Flutter at `values.elementAt(0)` (RangeError during build) — screen slice
  must decide crash-equivalent error state vs "no questions" (maintainer call);
  option strings ALREADY carry "A) " prefixes from the backend — never
  double-prefix in Compose; out-of-range chapter index → null slug → Dart
  TypeError in initState (core returns null, screen reproduces failure);
  same-frame double tap last-wins (no confirm step); error screen has no retry;
  transport-error inner text diverges (Dart ClientException vs IOException),
  wrap structure preserved; malformed-JSON 200 inner text diverges likewise
  (Dart FormatException vs kotlinx JsonDecodingException), single wrap kept.
  Practice slice must encode Dart 3.14 RangeError text for the zero-question
  crash — CORRECTED in 011 by execution: the EMPTY case reads "RangeError
  (index): Index out of range: no indices are valid: 0"; "index should be
  less than N: I" is the non-empty wording.
- **Dart mutable state:** `savings`/`years`/`annualReturns` are instance fields;
  a projection taken before income load is 6 × 0.0. Relevant to initial-frame UI.
- **Money formatting (CORRECTED in 005):** the 001 claim that Java `%.2f`
  "matches Dart `toStringAsFixed(2)` for all realistic amounts" was WRONG —
  `%.2f` rounds the shortest decimal repr, Dart rounds the exact binary value
  (1.005 → Dart "1.00", `%.2f` "1.01"; also 2.675, 0.015, 100.005, 999999.995,
  1e15+0.125). Never visible in 001 (its goldens are not near-ties). 005 swaps
  in exact `BigDecimal(double)` HALF_UP + Dart's "-0.00"/NaN/Infinity spelling;
  42 Dart-emitted goldens, on JVM and ART. The |x| ≥ 1e21 exponential
  spelling was closed in 006 (shortest round-trip digits, 5,965 Dart-emitted
  goldens) — `Money.format` now has NO known divergence from Dart.

- **004 accepted divergences (text utils, unreachable for maintainer-controlled
  ASCII module slugs):** (1) case mapping — Dart VM tables are older Unicode:
  749 code points (JDK 17; more on ART/ICU) where Dart leaves the char unchanged
  but `Character.toUpperCase/LowerCase` map it (Georgian Mtavruli, Cyrillic
  U+0524-052F, IPA letters…); never the reverse; ASCII/Latin-1 identical —
  verified by exhaustive comparison over all code points. (2) sort tie order for
  >33 modules — Dart `List.sort` is insertion sort (stable) up to 33 elements and
  dual-pivot quicksort (unstable) beyond; Kotlin `sortedBy` is stable. Input order
  is itself non-deterministic: backend `/subfolder` returns a Python `set` of
  str (hash-randomised per process; no PYTHONHASHSEED set), so no reproducible
  behaviour is lost.
- **004 carry-forwards for the course/lesson screen slices:** `/subfolder`
  order is random per backend process (set) and can include `""` (a blob named
  exactly `content/` → parts[1] == "") — the filter matters; `List<String>.from` throws on
  non-string titles → caught → EMPTY list, spinner off, no error UI;
  `getModuleNames` throws RangeError for an empty `_` part (`1_a__b`, trailing
  `_`) inside itemBuilder → Flutter error widget for that tile; skeleton shows 5
  "Module Name" tiles while loading; learning_page has 8 hard-coded lesson nodes
  regardless of content; `backgroundImages[moduleName]` only knows 3 display
  names — any other module passes null into `DecorationImage(image:)` (dynamic
  → TypeError at build; exact text unverified); lesson fetch failures (non-200,
  null content) render the literal "Failed to load content" as markdown and TTS
  reads it; `late String content` → tapping the speaker before load throws
  LateInitializationError (swallowed); `FutureBuilder(future: fetchFile())` is
  created in build, so every setState (incl. toggling TTS) RE-FETCHES the lesson
  and flashes the loader; TTS is en-US, pitch 0.8, cleaned text only.

- **005 carry-forwards for the dashboard screen slice:** month/year change
  fires `_loadExpenseData` + `_loadIncomeData` with NO cancellation — responses
  can land out of order, last-arriving wins (stale month shown); a failed
  expenses fetch keeps the PREVIOUS month's total in the "Expenses $x" text
  while the pie says "No data"; a malformed payload shows "No data" with the
  PARTIAL total; `-0.0` income renders "$-0.00"; add-income sets the displayed
  income to the ENTERED amount although `POST /income` ADDS (display ≠ backend
  until reload) and the call is not awaited (errors silently lost); income bar
  `Flexible(flex: 0)` when income is 0 (green bar collapses), negative amounts
  give negative flex (Flutter behaviour unverified); delete removes ALL same
  name+amount entries locally then reloads; empty category list still gets a
  legend dot, a 0-value pie slice and a "$0.00" tile; icon lookup is exact-case
  (8 names) else tags; snackbar texts per 002 carry-forwards.

## Chunk log

### 001 — Migration scaffolding + first parity slice (budget math)
- Branch: `migration/kotlin` → PR to `main`.
- Added: `android/` Gradle project (Compose, JDK 17, AGP 8.13.0), pure core
  `BudgetSplit` + `InvestmentProjection` + `Money`, 14 JVM characterisation
  tests, 1 instrumented e2e test, minimal Analysis screen, scripts (`run.sh`,
  `e2e.sh`), pre-commit hook, CI (`changes` → unit/e2e/backend → `ci-ok`),
  this playbook + ledger.
- `Money.format` (contributed in parallel during session 1): pure formatting
  core (`toStringAsFixed(2)` stand-in, Locale.US) replacing the screen-local
  helper; 3 tests — slice goldens, exact-binary-tie rounding, negative zero.
  **Deliberate divergence, recorded here:** Dart `toStringAsFixed(2)` switches
  to exponential notation at |value| >= 1e21; Java `%f` prints full digits.
  Unreachable for income/expense amounts — revisit only if a slice ever
  renders such values.
- Parity source: `income_analysis.dart:120-155`, read verbatim; goldens
  hand-derived; float op order preserved (exact-equality test).
- Adversarial review (subagent) + independent golden recomputation: port faithful;
  suite strengthened to 21 JVM tests — raw-bits op-order lock at MF year 2
  (11236.0 vs pow's 11236.000000000002; reviewer's suggested Stocks-year-2 point
  was verified NON-discriminating and rejected), exact literals (16105.1 /
  17623.416832 / 6666.666 do not round-trip), verbatim rate/type lists,
  negative/NaN/Inf/±0.0/underflow, headless split→projection chain, `Money.format`
  extracted to core with tests. testTags added to header texts.
- Verified: `./gradlew test assembleDebug` green; e2e 1/1 on emulator penny
  (API 36); install+launch+screenshot (`docs/screenshots/slice001.png`).
- Infra audit (subagent) pre-first-CI: blocker = missing `pull-requests: read`
  for dorny/paths-filter on PR events; warnings = invalid `build-root-directory`
  input on setup-gradle@v5, paths-filter v3 (node20) → v4, unbounded emulator
  boot waits in e2e.sh, arm64-only JAVA_HOME in env.sh, backend-check on 3.12
  vs Dockerfile 3.10, wrong e2e artifact paths, no unit-job timeout. Wrapper jar
  was stock 9.7.0 → regenerated to official 8.13 (sha 81a82aae…). `.gitignore`
  gained `.idea/ *.iml captures/ *.jks *.keystore`. Loop fixes pending maintainer
  OK (ask-first area).
- Open decisions: none blocking. Chatbot key handling and backend model
  migration flagged above for later slices.
- Coordination incident (2026-11-16): a second agent session wrote commits
  4afe490/49e1833/c13bcb2 concurrently with the orchestrating session;
  maintainer paused it. Its final commit converged with the maintainer's
  decisions (action bumps kept, shots stay in git, ledger reconciled).
  Lesson recorded in playbook: one writer per worktree.
- Verification: local unit + e2e green at 14 tests; CI run 43916459458 all
  green on the first run (android-unit 2m47s, android-e2e 4m34s on a cold
  API-36 emulator, backend-check, ci-ok). Suite then strengthened to 21 JVM
  tests by adversarial review. Run 43917491925 (hardening commit 6a222c4)
  failed on infra only: setup-gradle `dependency-graph: false` is not a valid
  enum (must be `disabled`) — ci-ok correctly blocked. Fixed in follow-up
  commit, which also bumps action majors (checkout v7, setup-java v6,
  setup-python v7). Run 43918765909 on the hardened conventional-history tip
  a123fda: all five jobs green (cold API-36 e2e included); PR #10 marked ready
  for maintainer review — merging is the maintainer's gate. Slice 002 must
  decide the int-income quirk (above) and needs INTERNET permission (ask-first).

### 002 — Expense/income API client + DTOs
- Branch `migration/002-expense-api` → PR #11. CI run 44084579687 green
  (android-unit, android-e2e, changes; backend-check legitimately skipped —
  ci-ok skip path now live-verified). PR #11 ready for maintainer review.
- Ported: `ExpenseUrls` (pure URL builders), `ExpenseDtos` (request-only,
  snake_case update body), `ExpenseApiException` (verbatim message format),
  `ExpenseService` (OkHttp, suspend, raw JsonObject GETs — no coercion).
  Stack: OkHttp 4.12.0 + kotlinx-serialization-json 1.7.3 + coroutines 1.9.0,
  MockWebServer for JVM contract tests; serialization plugin 2.0.21.
- Tests: 66 JVM total (21 from 001 + 12 URL + 6 JSON + 27 contract); e2e 1/1
  unchanged (no UI in slice). Goldens verified by EXECUTING Dart 3.14
  (brew dart-sdk now installed): Uri.replace/encodeQueryComponent semantics,
  jsonEncode double spelling, http 1.2.2 wire charset + latin1 fallback.
  Backend contract verified in-process by subagent (real router, stubbed
  Firestore, two FastAPI eras) — canned fixtures F01-F30 in review notes.
- Adversarial review caught one real drift: getIncome query must use
  encodeQueryComponent (space→+, &→%26, empty→bare key), NOT raw interpolation
  — fixed + goldens. Also: retryOnConnectionFailure(false) parity; read()
  status-before-decode tests; escaping/#/year-0/baseUrl goldens; test-smell fix
  (explicit tuples). Reviewer's "Response.body non-nullable" claim was WRONG
  (Kotlin API nullable) — compiler caught it; lesson: verify reviewer claims.
- Decisions: see quirks section (INTERNET approved; int-income PRESERVE;
  UTF-8 FIX; OkHttp timeouts kept; retries off = parity).
- Open: none blocking. Next: 003 MCQ models + grading.

### 003 — MCQ models + per-question reveal + fetch
- Branch `migration/003-mcq-grading` → PR #12. CI run 44091674562 green on
  3969dd8; PR #12 ready for maintainer review.
- Premise corrected: Flutter has NO scoring/results/threshold anywhere in the
  file's history — "grading" is the reveal colouring table only. Ported scope
  (a): models + verdict + progress/labels + transitions + slug table + fetch.
  A score feature would be NEW behaviour (own ledger row if ever requested).
- Ported: `McqModels` (decode-only, Dart cast-error texts reproduced verbatim —
  executed on Dart 3.14; first-value chapter, insertion order, duplicate-key
  last-wins), `McqState` (one-shot select, next no-op at last, letters
  charCode 65+i unbounded, progress double incl Infinity@0, labels),
  `McqChapters` (slug table, null out of range), `McqApiException` + dartRender
  (doubled "Exception: " wrap), `McqService` (GET num_question=5, exactly-200,
  non-object → Invalid response format, catch-all rewrap, retries off).
- Tests: 108 JVM total (66 prior + 18 models + 11 state + 13 contract);
  e2e 1/1 unchanged (no UI in slice).
  Backend fixtures verified in-process by subagent (real questionGen router,
  stubbed genai): 400 invalid chapter, 500 generic, empty-200, lowercase ans,
  raw UTF-8, fence-parse 500 matrix.
- Decisions: insertion order preserved (NO numeric sort — reviewer suggestion
  rejected as divergence); ans byte-exact (no normalisation); decode-only.
- Adversarial review: two real low-severity drifts in dartKind, both verified
  in Dart then fixed — JsonObject as cast SOURCE prints '_Map<String, dynamic>'
  (underscore), and exponent-form integers (1e2) are double in Dart (kotlinx
  longOrNull misclassified; now String.toLongOrNull). +8 regression guards.
- Open: practice-screen decisions queued in carry-forwards (AppBar title,
  zero-question crash policy). Next: 004 text utils.

### 004 — Course/lesson text utils (Dart string semantics)
- Branch `migration/004-text-utils` → PR (draft until CI green).
- Ported: `LessonText.cleanMarkdownText` (lesson_page.dart:53-66),
  `CourseText` — `capitalize` (course_page.dart:11-15), `sortModules` +
  `moduleSortKey` (:42-49), `moduleDisplayName` (:63-66), `lessonTitle` /
  `lessonFileName` (learning_page.dart:29-30) — and `DartText`, the Dart
  runtime string semantics they need.
- Characterised by EXECUTING Dart 3.14, exhaustively where it matters: per-BMP
  code unit tables for RegExp `\s`, `.`, multiline `^`, `trim`, `int.tryParse`
  padding; all-code-point case-mapping comparison vs JDK 17. Golden tables were
  EMITTED by Dart as Kotlin literals (no hand-typed goldens).
- Naive Kotlin would have drifted in 7 ways, each now locked by a test that a
  mutation run confirmed fails without the fix: Java `\s` is ASCII-only (Dart
  includes NBSP/U+3000/BOM…); Dart multiline `^` fires between `\r` and `\n`
  (`- a\r\n- b` → `a\rb`); Java `.` stops at U+0085, Dart's doesn't
  (`(a\u0085b)` → ``); Dart trim strips U+0085/BOM but not U+001C-1F (Kotlin
  is the reverse); `uppercase()` maps `ß`→`SS` and applies final sigma, Dart
  doesn't; `int.tryParse` accepts `0x` hex (64-bit wrap: `0xFFFFFFFFFFFFFFFF` →
  -1) and trims, while `toLongOrNull` accepts non-ASCII digits (`٣`). 12/12
  mutations killed.
- Tests: JVM +16 (DartTextTest 5, CourseTextTest 8, LessonTextTest 3 — 112
  clean goldens, 38 capitalize, 15 display-name, 74 int.tryParse, 16 sort
  tables). On-device +3 (`DartTextOnDeviceTest`): ART's `java.util.regex` is
  ICU-backed, so the regex classes are re-proven exhaustively on the emulator.
  e2e 4/4 locally (penny, API 36).
- Adversarial review (subagent, differential, verified by execution against
  the REAL compiled classes): 0 mismatches over 700k random/token markdown
  inputs and 300k+ int.tryParse/sort-key inputs (boundaries 2^63/2^64, 1000
  leading zeros); all 52k capitalize mismatches trace to the 749 documented
  code points (scope confirmed exact, never the reverse, no length changes);
  ≤33 stable / 34 unstable re-confirmed over 20k trials. Folded in: surrogate-
  in-parens goldens on ART (lone surrogates under ICU), and the golden helper
  now requires the Dart RangeError stand-in for "Dart threw" cases (any
  exception used to count). Noted, not changed: lessonTitle/FileName take Int
  (Dart int is 64-bit) — index is one of 8 hard-coded nodes, unreachable.
- Decisions: accepted divergences recorded above (newer-Unicode case pairs;
  >33-item tie order). Quirks preserved: `C# ` eaten by the heading regex,
  `* ` bullets leave a space, every one-line `(…)` deleted lazily, empty `_`
  part throws RangeError with Dart's text.

### 005 — Expense dashboard aggregation (+ Money.format parity fix)
- Branch `migration/005-expense-aggregation` → PR. Review: OpenCode agent
  (via Herdr) — merge authorised by maintainer once OC is green AND ci-ok green.
- Ported: `ExpenseAggregation` — `categoriesFor` (:171-179), `categoryTotals`
  (:184-189, :1137), `onExpensesFetched` / `onExpensesFetchFailed`
  (:146-169), `incomeFor` (:127-144), `barFlex` (:1074, :1084);
  `ExpenseDashboardText` — month names / initial month / year range, amount
  label, subtitle, palette (verified against Flutter 3.22 colors.dart),
  icon mapping with tags fallback.
- Characterised by EXECUTING the verbatim Dart methods on jsonDecode'd
  fixtures; Dart emitted all Kotlin golden literals (31 load fixtures incl. 15
  malformed shapes, 16 income, 24 flex, 42 toStringAsFixed). Doubles compared
  bit-for-bit.
- Found + fixed a merged-code parity bug: `Money.format` (001) — see quirks.
- Quirks preserved: subtotal-then-accumulate (0.8999999999999999 vs flat
  0.9 — my hand-derived "flat" value was wrong; the executed one is in the
  test); partial total survives a malformed payload; fetch failure keeps the
  previous total; only Dart-double income survives (int → 0.0); flex rounds
  half away from zero, clamps to int64, throws on NaN/Infinity.
- Tests: JVM 132 (124 + ExpenseAggregationTest 7 + MoneyTest +1 table);
  on-device +2 (`ExpenseAggregationOnDeviceTest`: Android BigDecimal is not
  the JDK's); e2e 6/6 locally incl. unchanged Analysis screen. Mutation run
  13/13 killed (incl. reverting Money to %.2f).

### 006 — App shell on fake services (+ Money ≥1e21 parity)
- Branch `migration/006-app-shell` → PR. Review: OpenCode via Herdr; merge
  when OC GREEN + ci-ok green (maintainer rule, round 5).
- Ported: route table verbatim (main.dart:44-56) as `AppRoutes`; AuthWrapper
  decision (main_functions.dart:11-23: waiting → spinner, user → Home, else
  Login, rendered INLINE like Flutter); AppColours as `PennyColors` + Material3
  `PennyTheme`; NavHost with every named route; edge-to-edge insets (API 36).
- Seam: `AuthService` (+ `AuthState`, `PennyUser`) with `FakeAuthService`
  mimicking the Firebase rules auth.dart:15-51 branches on (null on failure;
  weak-password < 6; email-already-in-use case-insensitive; invalid-email;
  sign-up signs in). Demo account `demo@penny.app` / `penny123`.
- TEMPORARY UI (replaced by 007/008): shell login ("Continue with demo
  account") and a shell home listing every route; unmigrated routes render
  `NotMigratedScreen`. The 001 Analysis demo is no longer the launch screen;
  its e2e renders the composable directly (assertions unchanged).
- Money: |x| ≥ 1e21 now returns Dart's `toStringAsExponential()` spelling
  (shortest round-trip digits; floor+ceiling candidates — half-even-only
  mutation fails 3 power-of-two goldens). Even-digit tiebreak is the
  ECMAScript rule, unreached by any golden.
- Tests: JVM 142 (+AuthServiceTest 4, AppRoutesTest 4, MoneyTest +2 incl. a
  5,965-line Dart-emitted resource); e2e 9/9 (+AppShellE2eTest 2,
  LaunchE2eTest 1). Screenshots: `docs/screenshots/slice006-{login,home}.png`.
- Visual divergence (deferred to screen slices): Google Fonts (dmSans,
  poppins, darkerGrotesque) not bundled yet — system font. (Superseded
  2026-12-06: the v2.1 artboard's Inter is bundled — see "Bundled Inter font"
  above.)

### 007 — Auth screens (login / sign-up / onboarding) on fakes
- Branch `migration/007-auth-screens` → PR. OC review + ci-ok → merge.
- Seams: `AuthService` grows customClaims, `signInWithProvider` (Google /
  GitHub, `SocialSignIn` = auth.dart's result map), `verifyPhoneNumber` /
  `signInWithSmsCode`; new `UserDirectory` (GET/POST /onboarding/{username},
  /set-custom-claims) and `UserPrefs` (SharedPreferences username/fullName).
  Fakes: `FakeUserDirectory` (POST overwrites, coins 0, blank or "/" username
  → FastAPI 404 {"detail":"Not Found"}), fixed fake Google/GitHub accounts
  (first sign-in isNewUser), phone code `123456` for E.164-ish numbers.
  Demo world: username `demo` / password `penny123` (claims demo / Demo User).
- Pure flows (`AuthFlows`), Flutter quirks kept: login takes a USERNAME
  (email lookup via directory), every failure silent (print only);
  fullName = Dart interpolation (`null` printed for a missing part); sign-up
  → onboarding; onboarding posts profile → claims "first last" → home, errors
  as SnackBar "An error occurred: Exception: …"; Google onboards only new
  users, GitHub on the LOGIN page also when the username claim is missing
  (signup page checks isNewUser only); phone always → onboarding
  (`isFirstTime = true` placeholder).
- Not mimicked yet: profile image upload (POST /prof) — avatar is a static
  placeholder; Google prefill is dead code in Flutter (route passes no args).
- Navigation divergence (stack shape only): Flutter pushes '/home' after
  sign-in; here "home" pops to the root, which AuthWrapper renders as Home.
- Visual: brand icons for Google/GitHub are letter badges ("G", "GH"); fonts
  are system (deferred; superseded 2026-12-06: the v2.1 artboard's Inter is
  bundled — see "Bundled Inter font" above). Screenshots:
  `docs/screenshots/slice007-{login,signup}.png`.
- Tests: JVM 152 (+AuthFlowsTest 10); e2e 14/14 (+AuthE2eTest 5: username
  login, silent wrong password, sign-up → onboarding → home → sign-out →
  log back in with the new username, Dart onboarding error text, phone flow).
  006 shell tests now drive the real login screen.

### 008 — Home on fakes
- Branch `migration/008-home` → PR. OC review + ci-ok → merge.
- Ported (`HomeLogic` + `HomeScreen`, home.dart): identity — claims win only
  when BOTH username and fullName claims exist, else both from prefs;
  greeting `'WELCOME,\n$fullName'` (Dart prints "null"); 2×2 grid with the
  HARD-CODED course progress ("74%" text, 0.7 ring) and Flutter routes
  (/coursepage, /budget, /stockprofile, /practice); Finance News = bundled
  `finance.json`, carousel ALWAYS 20 pages (page ≥ article count would be a
  Dart RangeError — unreachable, the file has exactly 20), null fields →
  "No title" / "No description" / via.placeholder.com; tap opens the article
  URL; dots indicator; bottom bar (home disabled, chat → /chatbot, person →
  /profilesettings); profile picture via new `ProfileImages` seam
  (`GET /prof/{username}` → url|null), refreshed every 50 min (signed URLs
  expire in 1 h). Coil 2.7.0 added for network images.
- TEMPORARY: the /profilesettings placeholder carries "Sign out" (Flutter's
  only sign-out lives there) via `AuthFlows.signOut` = auth sign-out +
  clearUserData (removes username/fullName prefs) — 007 review note 1.
- 007 review folded in: onboarding catches ALL exceptions like Dart
  `catch (e)` (test with an IOException-throwing directory); misnamed claims
  test renamed. Not mimicked (noted): phone auto-retrieval
  (verificationCompleted) — the fake always asks for the code.
- Divergences: the initial-frame RangeError flash (articles empty before
  readJson) cannot happen — the asset is read synchronously; Home's nested
  MaterialApp/Navigator is flattened into the single NavHost.
- Visual: asset illustrations sized in dp = PNG px (Flutter logical pixels).
  Screenshot `docs/screenshots/slice008-home.png`.
- Tests: JVM 160 (+HomeLogicTest 7, AuthFlowsTest +1); e2e 18/18
  (+HomeE2eTest 4; shell/auth e2e now use the real Home + profile sign-out).

### 009 — Expense tracker + dashboard screen on a fake backend
- Branch `migration/009-expense-tracker` → PR. OC review + ci-ok → merge.
- Seam: `ExpenseApi` extracted from the 002 `ExpenseService` (unchanged
  HTTP impl); `FakeExpenseBackend` mimics backend/routers/expenseTracker.py
  per user: amounts stored as floats, POST/PUT income ADD, missing filtered
  month → int 0 (int-income trigger, now exercised end-to-end), DELETE
  removes every same-name expense + cascades, UPDATE name+amount first hit
  (may move category), 404s → 400 {"detail":"404: …"} wrapped as
  "Failed to <action>: <body>", Python-truthiness filters. Demo user seeded
  for the current and previous month (`FakeExpenseRegistry.demo`).
- Screen (`ExpenseTrackerScreen`): tracker app bar + Dashboard/Analysis tabs
  (Analysis = placeholder until its slice); month/year pickers (±5 years);
  ring pie (centerSpaceRadius 70, radius 10, sectionsSpace 3, palette from
  005), Total, legend; income/expense card with flex bars (flex ≤ 0 → no bar,
  NaN/Inf → error stand-in); category cards → bottom sheet with edit/delete;
  add-expense and add-income dialogs; green/red SnackBars.
- Flows (`DashboardFlows`), Dart quirks kept: username = claim else prefs
  (no username → "Null check operator used on a null value" inside the try);
  "Please fill all fields"; `double.parse` outside the try → unparseable
  amount is SILENT (dialog stays); NaN/Infinity parse but fail jsonEncode
  ("Converting object to an encodable object failed: NaN"); doubled
  "Exception: Failed to …" SnackBars; edit keeps last valid amount, prefills
  Dart `toString` ("5.0"), int old amount → "type 'int' is not a subtype of
  type 'double'"; income tryParse → "Invalid amount entered", call NOT
  awaited, display = ENTERED amount while the backend adds; the sheet keeps
  its own list (edits mutate the tapped entry, deletes drop same name+amount).
- New Dart semantics in `DartText` (Dart-emitted goldens): `doubleTryParse`
  (46 cases) and `doubleToString` (34 cases); `Money` ≥1e21 now delegates to
  the shared shortest-digits engine (5,965 goldens still green).
- Divergences: delete-success toast rendered as a green SnackBar; Flutter's
  persistent bottom sheet → Material3 modal sheet; Flutter's NaN-income build
  error replaces the whole dashboard, here only the bar row shows the error.
- Tests: JVM 177 (+FakeExpenseBackendTest 8, DashboardFlowsTest 7,
  DartTextTest +2); e2e 24/24 (+ExpenseTrackerE2eTest 6: totals/legend/
  categories, month switch + int-0 income, add validation/silent/success,
  sheet edit + delete, income garbage + entered-not-sum, analysis tab).
  Screenshot `docs/screenshots/slice009-dashboard.png`.
- 008 review note folded in: unused `username` state removed from Home.

### 010 — Courses: module list → learning path → lesson + TTS, on fakes
- Branch `migration/010-courses` → PR. OC review + ci-ok → merge.
- Seam: `CourseContent` (`GET /subfolder`, `GET /get-file/{subfolder}/{file}`)
  with `FakeCourseContent`: 3 sample modules × 8 lessons whose display names
  hit exactly learning_page's three background keys; the title list is
  UNORDERED and contains "" like the backend's Python set; a missing file is
  a backend 500. `Speech` seam (flutter_tts) with `AndroidSpeech`
  (android.speech.tts) and a recording fake for tests.
- Ported: `CourseFlows` — modules = 004 filter + numeric sort, any malformed
  list → empty page; lesson content or the literal "Failed to load content";
  `LearningPath` — the CustomPainter geometry with Dart op order (circles,
  offset winding path, ≤ 40 hit test, 1900 logical px, reverse scroll so
  lesson 1 is at the bottom); `LessonSpeech` — en-US, pitch 0.8, 004 cleaner.
  Screens: course list (banner, "Modules", 5 "Module Name" skeleton tiles
  while loading, RangeError name → error tile), learning path (background by
  display name; unknown module → error stand-in like Flutter's TypeError),
  lesson (markdown via mikepenz multiplatform-markdown-renderer-m3 0.27.0 with
  Flutter's MarkdownStyleSheet sizes; speaker toggle; `late content` →
  tapping before load does nothing; the FutureBuilder-in-build quirk is kept:
  every toggle RE-FETCHES the lesson and flashes the loader).
- OC review round 1 → CHANGES REQUESTED (fixed): the TextToSpeech engine was
  never shut down (one leaked engine per lesson visit) and the dispose-time
  stop() ran on an already-cancelled scope. `Speech.release()` (stop +
  shutdown) now runs directly in onDispose; the init callback's ready/pending
  state is lock-guarded (binder thread vs main); completion handler set after
  speak like Flutter. e2e asserts release on leaving the lesson (mutation:
  removing it fails the test).
- Unverified Flutter suspicion (not reproduced): the painter fires onTap
  during paint with a retained tap location, so a repaint after returning
  from a lesson might reopen it.
- Test fix: `AuthE2eTest.wrongPasswordIsSilent` intermittently failed
  `assertIsDisplayed` while the IME animated; it now asserts the behaviour
  (no Home, still signed out, no prefs saved) — stronger, not looser.
- Tests: JVM 182 (+CourseFlowsTest 5); e2e 27/27 (+CourseE2eTest 3: sorted
  names with "" dropped; path tap → lesson → spoken cleaned text + stop;
  module without background → error). Note: touch-injection offsets are
  relative to a node's VISIBLE bounds (cost one debugging round).
  Screenshots `docs/screenshots/slice010-{courses,path,lesson}.png`.

### 011 — Practice list + MCQ page on a fake questions backend
- Branch `migration/011-practice` → PR. OC review + ci-ok → merge.
- Seam: `McqApi` (003 `McqService` implements it); its response half is now
  `McqService.interpret(code, body)`, shared by `FakeMcqBackend`, so the
  fake's error strings are the HTTP client's by construction (003 contract
  tests unchanged and green). The fake mimics questionGen.py: 10 questions
  regardless of `num_question`, display-name top key, "A) "-prefixed
  options, letter answers, unknown chapter → 400 {"detail":"Invalid
  chapter"}. Chapter 1 has real sample questions; the others generic.
- Screens: PracticeList — "List of Modules", one finished module (opens
  MCQPage(index 0)), two "unfinished" modules whose tap only prints (kept);
  MCQPage — FutureBuilder states (loader, "Error: Exception: Failed to load
  questions: Exception: …", data), AppBar hard-coded "Chapter 1" (parity
  default kept), "n/N" progress bar, "Question n/N", Hint → info toast
  (SnackBar here), options coloured by the 003 reveal table with ✓/✕,
  one-shot selection, "Next Question" always enabled and a no-op on the last
  question (no results screen), options never re-prefixed.
- Decisions taken as parity defaults (ledger carry-forwards from 003): empty
  chapter → the Dart RangeError text as an error screen (crash-equivalent);
  out-of-range chapter index → "type 'Null' is not a subtype of type
  'String'" error (unreachable: only index 0 is tappable).
- Tests: JVM 186 (+FakeMcqBackendTest 4); e2e 33/33 (+PracticeE2eTest 6:
  unfinished no-op + Chapter 1 opens, wrong answer reveal + lock, next to
  10/10 and no-op, hint, double-wrapped fetch error, empty-chapter
  RangeError). Screenshots `docs/screenshots/slice011-{practice,mcq}.png`.

### 012 — Profile Settings + Edit Profile on fakes
- Branch `migration/012-profile` → PR. OC review + ci-ok → merge.
- Seams grown: `AuthService.changePassword` (re-auth + update) and
  `deleteCurrentUser` with `AuthFailure(dartText)`; `UserDirectory`
  update/delete user + update/delete claims (fake: PUT replaces the `user`
  map and DROPS `coins`; DELETE cascades to the user's expenses doc and
  profile picture via an `onUserDeleted` hook, like delete_user);
  `ProfileImages.upload/delete` (DELETE succeeds even with no picture);
  `PennyServices.pickImage` (system PickVisualMedia by default; injectable).
- Flows (`ProfileFlows`), Flutter quirks kept: identity rules differ by page
  (Settings = Home's both-claims rule, Edit = username-claim rule); change
  password checks the mismatch first, never clears the dialog fields, shows
  `Failed to change password: <FirebaseAuthException.toString()>` — texts
  MIMICKED: "[firebase_auth/invalid-credential] The supplied auth credential is
  incorrect, malformed or has expired." / "[firebase_auth/weak-password]
  Password should be at least 6 characters" (unverifiable without a live
  project); phone users hit `user.email!` → "Null check operator used on a
  null value"; delete account = DELETE user → Storage delete of the loaded
  picture URL → DELETE claims → user.delete() → sign out + clear prefs → login
  — with a picture, the Storage delete FAILS after the server already wiped
  the data and the account survives (mimicked object-not-found, unverified);
  Edit Profile prefills `?? ''` (any non-string → all empty), shows the
  username as `username ?? ' '`, Save fires FOUR toasts (success, error, info,
  warning) all "Profile Updated Successfully", and ALWAYS saves the full name
  to prefs even if the update failed or no username was found; picture delete
  reports success even when there was nothing to delete.
- Divergences: toastification → a small `ToastHost` (opaque, tinted, 4 s);
  the delete-account success SnackBar is not shown after navigating to login
  (Flutter's root ScaffoldMessenger keeps it visible); returning from Edit
  Profile does not refresh Settings' name (same as Flutter: no initState).
- The 008 TEMPORARY sign-out placeholder is gone (real Sign Out button).
- Tests: JVM 195 (+ProfileFlowsTest 9); e2e 38/38 (+ProfileE2eTest 5:
  identity + sign out, change password mismatch→success→next login, edit
  prefill + four toasts + claims, picture upload→delete, delete account).
  Screenshots `docs/screenshots/slice012-{settings,edit-toasts}.png`.

### 013 — Analysis tab on the fake backend (+ 012 review follow-ups)
- Branch `migration/013-analysis` → PR. OC review + ci-ok → merge.
- Ported (`AnalysisLogic` + `AnalysisTab`, income_analysis.dart): income THEN
  expenses in ONE try — an int income (the backend's `0` for a month without
  income) is a TypeError that zeroes the income AND wipes the expenses, so a
  month with expenses but no income entry shows "No data available for $month
  $year" (e2e-asserted); lazy `.cast<Map>()` (element types unchecked at
  load); 50/30/20 split via the 001 `BudgetSplit`; investment bar chart (001
  projection, 6 year groups × 4 rods, maxY = largest value, `$value.toInt()`
  labels); per-category pie pager (amount/total*100, only when the total is
  finite and > 0; centerSpaceRadius 80) with the page's OWN palette (pink,
  deepPurple, deepOrange, blueAccent, teal, yellow), card total via
  `amount as double? ?? 0.0`, names via Dart interpolation; flex bars with the
  005 half-away rounding. Goldens emitted by executing the verbatim Dart
  (dart013/an.dart, 9 fixtures).
- 012 review notes folded in: deleteAccount/saveProfile catch every exception
  like Dart `catch (e)` (test with an IOException directory); a second
  picture tap supersedes a pending picker request instead of hanging it.
- Process note: a CI watch printed `ci-ok:` with an empty conclusion (race in
  the status read); PR #21 was confirmed completed/success after merging.
  From now on `gh pr checks` must show ci-ok pass immediately before merge.
- Tests: JVM 199 (+AnalysisLogicTest 3, ProfileFlowsTest +1); e2e 41/41
  (+AnalysisTabE2eTest 3: demo split + first category, expenses-without-
  income month → no data, previous month). Screenshots
  `docs/screenshots/slice013-analysis{,-pies}.png`.

### 014 — Market (stocks) page on a synthetic fake market
- Branch `migration/014-stocks` → PR. OC review + ci-ok → merge.
- Seam: `StockMarket` (`/stocks/live`, `/stocks/historical`: chronological
  `{"YYYY-MM-DD HH:MM:SS": {Open, High, Low, Close, …}}`, unknown ticker →
  `{}`); `FakeStockMarket` = seeded random walk per ticker (390 minute bars
  from 09:30 "live"; weekday daily bars, end-exclusive, for history).
  Backend `/stocks/buy|sell` stay unused (broken; Flutter trades locally).
- Ported (`StockLogic` + `StockScreen`), quirks kept and Dart-executed:
  every price is HARD-CODED ($387 / Open $133 / High $129 / Low $333;
  stockDetails' numbers unused); holdings are a local double map with NO
  validation — "Bought 0.0 / -1.0 / NaN shares", sell allowed iff qty <=
  available (negatives sell "up", NaN fails "Not enough shares to sell"),
  exactly 0 removes the key; `${holdings[s] ?? 0}` prints "0.0" (executed —
  Dart infers the literal as double); search = ticker OR name contains
  (case-insensitive; "inc" matches all six INC. names); picking a stock
  always loads LIVE data whatever range is selected; 1D refreshes every
  minute; date ranges subtract n×24 h so DST shifts the start date (executed
  under America/New_York: 2026-03-09 00:30 − 1 day → 2026-03-07); an int
  Close aborts the update and keeps the old points; chart x bounds are the
  FIRST/LAST points, y the min/max; green line, no axes.
- Tests: JVM 204 (+StockLogicTest 5); e2e 44/44 (+StockE2eTest 3: hard-coded
  card + 0.0 holdings, buy → oversell error → sell to 0.0, search → NKE +
  range switch). Screenshot `docs/screenshots/slice014-market.png`.

### 015 — Gemini Chat page on a fake chat model (ALL Flutter routes migrated)
- Branch `migration/015-chatbot` → PR. OC review + ci-ok → merge.
- Seam: `ChatModel.streamGenerateContent(question): Flow<List<String>>`
  (one event per chunk, each a list of parts = `event.content.parts`).
  Flutter calls Gemini FROM THE APP with a bundled API key — the security
  decision stays open; the fake (`FakeChatModel`) streams canned
  finance-assistant replies sentence by sentence (keyword-matched: budget,
  save, invest, debt/loan; otherwise an intro line). NEW behaviour by design.
- Ported (`ChatLogic` + `ChatbotScreen`), Dart-executed (dart015/fold.dart):
  parts fold `"$previous ${part}"` → every reply starts with a SPACE and a
  space is inserted at every chunk boundary; events append to the newest
  message if it is Gemini's, else prepend a new one (a user message sent
  mid-stream splits the reply); newest-first list; new chat ids
  "New Chat ${keys.length}" (New Chat 1, 2, …); events land in whichever
  chat is CURRENT when they arrive (switching chats mid-reply moves the rest
  of it); stream errors are invisible; history is in-memory (lost on leave);
  drawer "Chat History" with selection; user bubbles plain text on
  buttonColor, Gemini bubbles markdown on cardColor; empty input not sent
  (DashChat behaviour, unverified detail); bottom bar home / chat (disabled) /
  profile.
- 014 review note 1 folded in: re-tapping the SELECTED range re-fetches and
  restarts the 1D timer like Flutter (tap counter in the effect key; e2e with
  a counting market; removing the counter fails it).
- With /chatbot done every named Flutter route is migrated: the
  `NotMigratedScreen` fallback was removed; shell/home e2e now assert real
  pages.
- OC review: six routes (courses, learning, lesson, practice, mcq, budget)
  were registered TWICE in PennyApp's NavHost — an artifact of earlier text
  splices (harmless: identical blocks, later wins); removed (15 unique
  destinations).
- Fix found by visual review: the window PANNED under the keyboard (no soft
  input mode declared) — MainActivity now uses `adjustResize`; app bar and
  bottom bar stay visible while typing (affects every text-input screen).
- Tests: JVM 209 (+ChatLogicTest 4); e2e 48/48 (+StockE2eTest 1; ChatbotE2eTest 3: streamed
  markdown reply, numbered chats keep separate history, empty input + bottom
  bar). Screenshot `docs/screenshots/slice015-chat.png`.

### 016 — v2.1 Warm Terracotta redesign (artboard → app) — merged, PR #25 (`86afef3`)

Source of truth: `.lavish/penny-v21-artboard.html` (gitignored Lavish
artboard; frame numbers cited below). One branch, maintainer-approved full
redesign: 15 core screens + the 6-screen state library.

- Design system: `PennyTheme` (Warm Terracotta tokens = the four existing
  brand colours + sand/soft/sage/gold/neg washes) + `PennyKit` (48dp
  targets, pill buttons, notices, tags, cards, sheets, the labelled
  bottom navigation Home/Budget/Learn/Profile).
- New pure core (all JVM-tested against the artboard's own "Dataset
  check": income ₹85,000, spend ₹31,450, SIP ₹17,000 → retained ₹53,550,
  unallocated ₹36,550): `PlanMath` (targets/remainders, lenient income,
  month stepper), `Inr`, `SipIllustration`, `QuickLog`, `LearnProgress`
  (+`McqChapters`/`QuizText` moved out of the retired McqState),
  `LearnStore`, `Allocations`, `TransactionMeta`, `Connectivity`,
  `ProfileExtras` (S02 impact list, S05 dirty guard, CSV export),
  recovery on `AuthService`/`FakeAuthService` (deterministic clock,
  seeded expired 824109, fresh code 123456), `AuthFlows.signUpWithProfile`
  + email/username resolution, `HomeLogic.daypart/hello`.
- Screens: Login (01), Recovery (02), SignUp (03, folds onboarding;
  social/OTP accounts still complete via Onboarding), Home (04 + S03
  first-run), Budget with Spending/Plan segments + Quick Log sheet (06) +
  category sheet (07) + S01 delete-with-undo + S04 offline, Learn path
  (09) + lesson reader (10) + boss quiz (11) + results (12), Penny AI
  (13 + S06 states, threads), Profile (14) + edit (15) + S02 delete
  modal + S05 unsaved guard. Stocks re-themed, reached from Profile →
  Tools (v2.1 IA drops the home grid; feature kept).
- Demo world: `DemoMonth` seeds the artboard's 18-transaction November.
  Tests: JVM 235 (12 new/rewritten suites); e2e rewritten for v2.1, 46/46
  green on the emulator (AppShell, Auth, Recovery, Home incl. first-run,
  Budget, Learn, Quiz, Ai, Offline, Profile, Stock + the on-device core
  suites). Screenshot set: `docs/screenshots/v21-*.png` (13 screens).
- e2e-loop lessons (the suite found real app bugs, all fixed): clickable
  scrim merging modal children away (ConfirmModal restructured), tags on
  clickable nodes not their children, chat lists must anchor newest at
  the bottom, streaming replies race immediate asserts, and
  performTextInput appends (tests must clear).
