"""Concurrent first writes (review of PR #28). Postgres only: the SQLite test
engine is a single shared connection, so it cannot interleave transactions."""
import os
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient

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
