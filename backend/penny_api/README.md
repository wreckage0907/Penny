# Penny API (FastAPI + Postgres)

The Penny backend. It replaced the Firebase-backed app surface by surface
(B1–B7); the legacy app was removed once the last slice landed — git history
preserves it. The migration decisions live in git history and the
`flutter-final` tag; the wire contract is pinned by `penny_api/tests`.

| Slice | Routes |
|---|---|
| B1 | `/expenses/{user_id}` (POST/GET/PUT/DELETE), `/income/{user_id}` (POST/GET), `PUT /income/{user_id}/{year}/{month}`, `/health` |
| B2 | `/auth/signup`, `/auth/login`, `/auth/me` (GET/DELETE), `/auth/password`, `/auth/reauthenticate`, `/auth/reset/request`, `/auth/reset/complete`, `/usernames/{username}`, `/onboarding/{username}` (POST/GET/PUT/DELETE), `/set-custom-claims`, `/update-custom-claims/{uid}`, `/delete-custom-claims/{uid}` |
| B3 | `/meta/{user_id}` (GET `?year&month`, PUT), `/allocations/{user_id}` (GET `?year&month`, POST), `/learn/me` (GET/PUT) |
| B4 | `POST /chat` (Penny AI on Gemini) |
| B5 | `/prof/{user_id}` (GET/PUT/DELETE), `GET /prof/{user_id}/image?v&exp&sig` (signed link, no token) |
| B6 | `GET /subfolder`, `GET /get-file/{unit}/{file}` (incl. `…/titles`), `GET /generate_questions/{chapter}` |
| B7 | `GET /stocks/live?ticker`, `GET /stocks/historical?ticker&start_date&end_date` (Yahoo Finance) |

The B1 routes keep the legacy wire contract response for response, quirks
included (see `ledger.py`).

**Auth (B2).** Every route except `/health`, sign-up, login, the reset pair
and `/usernames` needs `Authorization: Bearer <token>`. Tokens are HS256
JWTs (`sub` = uid, `ver` = the account's token version, 30-day expiry),
signed with `PENNY_JWT_SECRET`. A password change, reset or account
deletion bumps the version, which revokes every older token. `/expenses`,
`/income`, `/onboarding/{user_id}`, `/meta`, `/allocations` and `/prof` answer only
the account that owns that username (403 otherwise); `/learn/me` and
`/chat` act for the caller's own account; the B6 content and B7 market routes need only a signed-in token. Login takes an email (case-insensitive) or a
username. Passwords are hashed with scrypt. In dev, password-reset codes are
logged on the server (`WARNING: DEV ONLY - password reset code for …`)
instead of emailed.

## Run it locally

From `backend/`:

```sh
python3 -m venv penny_api/.venv
penny_api/.venv/bin/pip install -r penny_api/requirements.txt
docker compose -f penny_api/docker-compose.yml up -d --wait   # Postgres on :5432
PENNY_JWT_SECRET=dev-only-secret-at-least-32-characters \
  penny_api/.venv/bin/uvicorn penny_api.main:create_app --factory --host 0.0.0.0 --port 8000
```

`PENNY_JWT_SECRET` is required (at least 32 characters; the app refuses to
start without it). `PENNY_DATABASE_URL` overrides the database (default: the
compose Postgres). Tables are created on startup. There is no migrations
tool yet: `create_all` adds missing tables but never alters existing ones,
so after a schema change, drop the dev tables first (B1 → B2 added
`users`, `profiles` and `reset_codes`; B3 added `tx_meta`, `allocations` and
`learn_states`, and changed nothing else, so `create_all` adds them; B5
added `profile_pictures` the same way).

**Profile pictures (B5).** `PUT /prof/{user_id}` takes the image bytes as the
body (JPEG, PNG, GIF or WebP, read from the bytes; at most 1 MiB; the app
sends a 640 px JPEG). `GET` returns a link to `/prof/{user_id}/image` signed
with a key derived from `PENNY_JWT_SECRET`, valid until the end of the next
hour and retired when the picture changes. The link's host is the one the
request used (`http://10.0.2.2:8000/…` from the emulator).

**Course content (B6).** Lessons and practice questions are read-only files
shipped with the API under `content/`, read once at startup (restart to
pick up a change): `content/courses/{unit}/{file}.md` mirrors the legacy
Storage bucket's `content/{unit}/{file}.md`, so the real lessons drop in as
they are; a lesson's title for `/get-file/{unit}/titles` is its first `#`
heading (minus a leading `Lesson N:`). `content/questions.json` is the
question bank, `{chapter: {"display": …, "questions": [{question, options,
ans, hint}]}}`. Both hold the sample lessons and questions the app showed
before B6; there is no question generation.

**Market data (B7).** `/stocks/live` and `/stocks/historical` fetch
Yahoo Finance's chart API (what the legacy yfinance wrapped) and answer in
the legacy yfinance JSON shape, stamped in the exchange's local time. No
key is needed; only the ticker and dates are sent to Yahoo. Answers are
cached (live 1 minute, historical 15 minutes, shared by all accounts) and
each account may ask 60 times a minute. Yahoo unreachable → 502
`market-unavailable`; `PENNY_MARKET_DATA=off` turns the routes off (503).
The tests never reach Yahoo (conftest's market is offline).

**Penny AI (B4).** `GEMINI_API_KEY` enables `POST /chat`; without it the
route answers 503 `chat-unavailable` and everything else works. The key
stays on the server, never in the app. `PENNY_GEMINI_MODEL` overrides the
model (default `gemini-3.5-flash-lite`). The repo-root `.env` (gitignored)
can hold the key: `set -a && . ../.env && set +a` before starting uvicorn.
Each account may ask 20 questions a minute. The question, the thread and
the month's snapshot are sent to Google's Gemini API.

## Point the Android app at it

Add to `android/local.properties` (gitignored):

```
penny.apiUrl=http://10.0.2.2:8000
```

Then build with `scripts/run.sh` (or pass `-Ppenny.apiUrl=…` to Gradle).
Create an account on the sign-up screen (the database starts empty), or
sign in with an email or username. Accounts, profiles, expenses, income,
transaction details (Quick Log day and payment), recorded SIP / goal
allocations and learning progress persist in Postgres, and the session
survives app restarts. Google and Phone OTP say they are not available yet.
Profile pictures, the market and Penny AI's replies are still the demo
fakes. Remove the line to go back to the all-fake app (what CI and the
e2e suite use).

## Tests

```sh
penny_api/.venv/bin/python -m pytest penny_api                       # SQLite
docker exec penny_api-postgres-1 psql -U penny -c "CREATE DATABASE penny_test"
PENNY_TEST_DATABASE_URL=postgresql+psycopg://penny:penny@localhost:5432/penny_test \
  penny_api/.venv/bin/python -m pytest penny_api                       # + Postgres
```
