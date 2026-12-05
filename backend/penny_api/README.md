# Penny API (FastAPI + Postgres)

The replacement for the Firebase-backed app in `backend/main.py`. It is ported
one surface at a time. The plan and every decision are in
`docs/migration/LEDGER.md` ("Real stack: FastAPI + Postgres").

| Slice | Routes |
|---|---|
| B1 | `/expenses/{user_id}` (POST/GET/PUT/DELETE), `/income/{user_id}` (POST/GET), `PUT /income/{user_id}/{year}/{month}`, `/health` |

The routes keep the legacy wire contract response for response, quirks
included (see `ledger.py`). There is no auth yet: `user_id` comes from the
URL, as in the legacy API.

## Run it locally

From `backend/`:

```sh
python3 -m venv penny_api/.venv
penny_api/.venv/bin/pip install -r penny_api/requirements.txt
docker compose -f penny_api/docker-compose.yml up -d --wait   # Postgres on :5432
penny_api/.venv/bin/uvicorn penny_api.main:app --host 0.0.0.0 --port 8000
```

`PENNY_DATABASE_URL` overrides the database (default: the compose Postgres).
Tables are created on startup. There is no migrations tool yet.

## Point the Android app at it

Add to `android/local.properties` (gitignored):

```
penny.apiUrl=http://10.0.2.2:8000
```

Then build with `scripts/run.sh` (or pass `-Ppenny.apiUrl=…` to Gradle).
Sign in as demo@penny.app / penny123: expenses and income now persist in
Postgres. Everything else is still the demo fakes. Remove the line to go
back to the all-fake app (what CI and the e2e suite use).

## Tests

```sh
penny_api/.venv/bin/python -m pytest penny_api                       # SQLite
docker exec penny_api-postgres-1 psql -U penny -c "CREATE DATABASE penny_test"
PENNY_TEST_DATABASE_URL=postgresql+psycopg://penny:penny@localhost:5432/penny_test \
  penny_api/.venv/bin/python -m pytest penny_api                       # + Postgres
```
