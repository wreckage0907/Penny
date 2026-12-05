"""Concurrent first writes (review of PR #28). Postgres only: the SQLite test
engine is a single shared connection, so it cannot interleave transactions."""
import os
import threading
import time
from concurrent.futures import ThreadPoolExecutor, wait

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import text

from .conftest import register

pytestmark = pytest.mark.skipif(
    not os.getenv("PENNY_TEST_DATABASE_URL"), reason="needs PENNY_TEST_DATABASE_URL (Postgres)"
)

N = 8


def _hammer(client, request):
    with ThreadPoolExecutor(N) as pool:
        return list(pool.map(lambda i: request(client, i), range(N)))


@pytest.fixture
def new(engine, app):
    """A signed-in client for the freshly onboarded user "new" (Postgres only)."""
    if engine.dialect.name != "postgresql":
        pytest.skip("Postgres only")
    with TestClient(app) as client:
        client.headers["Authorization"] = f"Bearer {register(client, 'new')}"
        yield client


def test_concurrent_first_expenses_for_a_new_user_all_land(new):
    codes = _hammer(new, lambda c, i: c.post("/expenses/new", json={
        "name": f"e{i}", "amount": 1, "category": "Food", "year": 2024, "month": "May",
    }).status_code)
    assert codes == [200] * N
    rows = new.get("/expenses/new").json()["2024"]["May"]["categories"]["Food"]
    assert len(rows) == N


def test_concurrent_first_income_adds_for_a_month_all_count(new):
    new.post("/income/new", json={"amount": 1, "year": 2024, "month": "January"})
    codes = _hammer(new, lambda c, i: c.post(
        "/income/new", json={"amount": 100, "year": 2024, "month": "February"}).status_code)
    assert codes == [200] * N
    assert new.get("/income/new").json() == {"2024": {"January": 1.0, "February": 100.0 * N}}


@pytest.fixture
def pg_app(engine, app):
    if engine.dialect.name != "postgresql":
        pytest.skip("Postgres only")
    return app


def test_concurrent_signups_with_one_email_give_one_account_and_409s(pg_app):
    with TestClient(pg_app) as c:
        codes = _hammer(c, lambda c, i: c.post(
            "/auth/signup", json={"email": "same@penny.app", "password": "penny123"}).status_code)
    assert sorted(codes) == [200] + [409] * (N - 1)


def test_concurrent_onboardings_of_one_username_give_one_owner_and_409s(pg_app):
    with TestClient(pg_app) as c:
        tokens = [c.post("/auth/signup", json={"email": f"u{i}@penny.app", "password": "penny123"})
                  .json()["token"] for i in range(N)]
        codes = _hammer(c, lambda c, i: c.post("/onboarding/taken", headers={
            "Authorization": f"Bearer {tokens[i]}"}, json={
            "first_name": "a", "last_name": "b", "email": "e", "phone": ""}).status_code)
    assert sorted(codes) == [200] + [409] * (N - 1)


# --- PR #29 review ------------------------------------------------------------

def _together(n, request):
    """Run request(i) on n threads released at once (a barrier), so their
    transactions really overlap."""
    gate = threading.Barrier(n)

    def run(i):
        gate.wait()
        return request(i)

    with ThreadPoolExecutor(n) as pool:
        return list(pool.map(run, range(n)))


def test_concurrent_wrong_reset_codes_still_burn_the_code_after_five(pg_app, sent_codes):
    """The attempt counter was a read-modify-write: 16 racing guesses left it
    at 2-4 and the real code still worked. Now the account row is locked."""
    with TestClient(pg_app) as c:
        register(c, "victim")
        c.post("/auth/reset/request", json={"email": "victim@penny.app"})
        code = sent_codes[-1][1]
        wrong = f"{(int(code) + 1) % 10**6:06d}"
        results = _together(16, lambda _: c.post("/auth/reset/complete", json={
            "email": "victim@penny.app", "code": wrong, "new_password": "hacked1",
        }).json()["result"])
        assert results == ["invalid-code"] * 16
        late = c.post("/auth/reset/complete", json={
            "email": "victim@penny.app", "code": code, "new_password": "hacked1"}).json()
        assert late == {"result": "expired-code"}


def test_concurrent_password_changes_leave_one_winner_and_revoke_the_rest(new):
    """token_version was assigned, not incremented: both racers got working
    tokens. The loser's token was revoked by the winner's change: 401."""
    codes = _together(N, lambda i: new.post("/auth/password", json={
        "current_password": "penny123", "new_password": f"newpass{i}"}).status_code)
    assert sorted(codes) == [200] + [401] * (N - 1)


def test_a_write_racing_account_deletion_leaves_nothing_for_the_next_owner(pg_app):
    """A POST /expenses that passed the owner check before the deletion
    committed used to orphan its row, inherited by whoever claimed the
    username next. The rows now reference the account (FK cascade)."""
    with TestClient(pg_app) as c:
        auth = {"Authorization": f"Bearer {register(c, 'gone')}"}

        def act(i):
            if i == 0:
                return c.delete("/auth/me", headers=auth).status_code
            return c.post("/expenses/gone", headers=auth, json={
                "name": f"e{i}", "amount": 1, "category": "Food", "year": 2024, "month": "May",
            }).status_code

        codes = _together(N, act)
        assert codes[0] == 200
        # A racing write either landed before the deletion (then cascaded),
        # or found the account gone: at the owner check or at commit (401).
        assert set(codes[1:]) <= {200, 401}
        heir = {"Authorization": f"Bearer {register(c, 'gone', email='heir@penny.app')}"}
        assert c.get("/expenses/gone", headers=heir).json() == {}


# --- PR #29 review, round 2 -----------------------------------------------------

def _account(c, username):
    return {"Authorization": f"Bearer {register(c, username)}"}


def _deleted_mid_request(engine, client, auth, request):
    """Deterministic interleaving: hold the account row, start [request],
    wait until it is blocked on that row (after its token check passed),
    delete the account, release. The request must then answer 401."""
    uid = client.get("/auth/me", headers=auth).json()["uid"]
    with engine.connect() as holder:
        holder.execute(text("SELECT 1 FROM users WHERE uid = :u FOR UPDATE"), {"u": uid})
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(request)
            with engine.connect() as watcher:
                for _ in range(250):
                    waiting = watcher.execute(text(
                        "SELECT count(*) FROM pg_stat_activity "
                        "WHERE wait_event_type = 'Lock' AND datname = current_database()")).scalar()
                    if waiting:
                        break
                    time.sleep(0.02)
                else:
                    pending.cancel()
                    raise AssertionError("the request never waited on the account row")
            holder.execute(text("DELETE FROM users WHERE uid = :u"), {"u": uid})
            holder.commit()
            return pending.result(timeout=10)


def test_a_deletion_that_finds_the_account_already_deleted_is_a_401(engine, pg_app):
    with TestClient(pg_app) as c:
        auth = _account(c, "twice")
        r = _deleted_mid_request(engine, c, auth, lambda: c.delete("/auth/me", headers=auth))
    assert r.status_code == 401, r.text


def test_a_password_change_that_finds_the_account_deleted_is_a_401(engine, pg_app):
    with TestClient(pg_app) as c:
        auth = _account(c, "torn")
        r = _deleted_mid_request(engine, c, auth, lambda: c.post("/auth/password", headers=auth, json={
            "current_password": "penny123", "new_password": "newpass1"}))
    assert r.status_code == 401, r.text


def test_an_in_place_expense_edit_waits_for_a_deletion_and_gets_a_401(engine, pg_app):
    """The same-category PUT mutated a loaded row and hit StaleDataError
    (500) when the deletion committed first. Data routes now share-lock the
    account row, so they wait for a deletion in progress."""
    with TestClient(pg_app) as c:
        auth = _account(c, "edit")
        c.post("/expenses/edit", headers=auth, json={
            "name": "tea", "amount": 1, "category": "Food", "year": 2024, "month": "May"})
        r = _deleted_mid_request(engine, c, auth, lambda: c.put(
            "/expenses/edit", params={"year": 2024, "month": "May"}, headers=auth, json={
                "old_name": "tea", "old_amount": 1, "old_category": "Food",
                "new_name": "tea", "new_amount": 2, "new_category": "Food"}))
    assert r.status_code == 401, r.text


# --- PR #29 review, round 3 -----------------------------------------------------

def test_onboarding_and_claims_that_find_the_account_deleted_are_401s(engine, pg_app):
    with TestClient(pg_app) as c:
        token = c.post("/auth/signup", json={"email": "late@penny.app", "password": "penny123"}).json()["token"]
        auth = {"Authorization": f"Bearer {token}"}
        r = _deleted_mid_request(engine, c, auth, lambda: c.post("/onboarding/late", headers=auth, json={
            "first_name": "a", "last_name": "b", "email": "e", "phone": ""}))
        assert r.status_code == 401, r.text
        auth = _account(c, "claims")
        uid = c.get("/auth/me", headers=auth).json()["uid"]
        r = _deleted_mid_request(engine, c, auth, lambda: c.post("/set-custom-claims", headers=auth, json={
            "uid": uid, "username": "claims", "fullName": "C"}))
        assert r.status_code == 401, r.text


def test_reads_do_not_wait_behind_an_account_lock(engine, pg_app):
    """A slow GET must not hold up a deletion or password change, so reads
    take no lock: with the account row held elsewhere, they still answer."""
    with TestClient(pg_app) as c:
        auth = _account(c, "reader")
        uid = c.get("/auth/me", headers=auth).json()["uid"]
        pool = ThreadPoolExecutor(2)
        with engine.connect() as holder:
            holder.execute(text("SELECT 1 FROM users WHERE uid = :u FOR UPDATE"), {"u": uid})
            try:
                reads = [pool.submit(c.get, path, headers=auth)
                         for path in ("/expenses/reader", "/onboarding/reader")]
                done, _ = wait(reads, timeout=5)
            finally:
                holder.rollback()  # release first, so a blocked read can finish
                pool.shutdown(wait=True)
        assert len(done) == 2, "reads waited behind the account lock"
        assert [r.result().status_code for r in reads] == [200, 200]


# --- B3 ---------------------------------------------------------------------------

def test_b3_writes_that_find_the_account_deleted_are_401s(engine, pg_app):
    """Each write waits on the account row while it is being deleted, then
    answers like a revoked token: never a 500, never an orphan row. (The
    owner FK alone already guarantees this outcome — its check waits on the
    held row and fails at commit; the share-lock writes take is B2's
    convention, which also refuses a token revoked mid-request.)"""
    writes = {
        "meta": lambda c, u, a: c.put(f"/meta/{u}", headers=a, json={
            "year": 2024, "month": "May", "category": "F", "name": "x", "payment": "UPI"}),
        "allocation": lambda c, u, a: c.post(f"/allocations/{u}", headers=a, json={
            "kind": "SIP", "label": "SIP", "amount": 1, "year": 2024, "month": "May"}),
        "learn": lambda c, u, a: c.put("/learn/me", headers=a, json={"state": {"coins": 1}}),
    }
    with TestClient(pg_app) as c:
        for name, write in writes.items():
            username = f"gone{name}"
            auth = _account(c, username)
            r = _deleted_mid_request(engine, c, auth, lambda: write(c, username, auth))
            assert r.status_code == 401, (name, r.text)
    with engine.connect() as db:
        for table in ("tx_meta", "allocations", "learn_states"):
            assert db.execute(text(f"SELECT count(*) FROM {table}")).scalar() == 0, table


def test_concurrent_detail_puts_for_one_expense_all_succeed(new):
    results = _hammer(new, lambda c, i: c.put("/meta/new", json={
        "year": 2024, "month": "May", "category": "F", "name": "x", "day": i + 1, "payment": "UPI"}))
    assert [r.status_code for r in results] == [200] * N
    assert len(new.get("/meta/new", params={"year": 2024, "month": "May"}).json()["entries"]) == 1


def test_concurrent_first_learning_saves_all_succeed(new):
    results = _hammer(new, lambda c, i: c.put("/learn/me", json={"state": {"coins": i}}))
    assert [r.status_code for r in results] == [200] * N
    assert new.get("/learn/me").json()["state"]["coins"] in range(N)


# --- B5 ---------------------------------------------------------------------------

JPEG = b"\xff\xd8\xff\xe0" + b"j" * 64


def test_a_picture_upload_that_finds_the_account_deleted_is_a_401(engine, pg_app):
    with TestClient(pg_app) as c:
        auth = _account(c, "gonepic")
        r = _deleted_mid_request(engine, c, auth, lambda: c.put("/prof/gonepic", headers=auth, content=JPEG))
        assert r.status_code == 401, r.text
    with engine.connect() as db:
        assert db.execute(text("SELECT count(*) FROM profile_pictures")).scalar() == 0


def test_concurrent_first_picture_uploads_all_succeed_and_one_wins(new):
    results = _together(N, lambda i: new.put("/prof/new", content=JPEG + bytes([i])))
    assert [r.status_code for r in results] == [200] * N
    url = new.get("/prof/new").json()["url"]
    assert url in [r.json()["url"] for r in results]
