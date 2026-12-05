"""Concurrent first writes (review of PR #28). Postgres only: the SQLite test
engine is a single shared connection, so it cannot interleave transactions."""
import os
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient

from penny_api.main import create_app

pytestmark = pytest.mark.skipif(
    not os.getenv("PENNY_TEST_DATABASE_URL"), reason="needs PENNY_TEST_DATABASE_URL (Postgres)"
)

N = 8


def _hammer(engine, request):
    with TestClient(create_app(engine)) as client:
        with ThreadPoolExecutor(N) as pool:
            return list(pool.map(lambda i: request(client, i), range(N)))


@pytest.fixture
def pg_engine(engine):
    if engine.dialect.name != "postgresql":
        pytest.skip("Postgres only")
    return engine


def test_concurrent_first_expenses_for_a_new_user_all_land(pg_engine):
    codes = _hammer(pg_engine, lambda c, i: c.post("/expenses/new", json={
        "name": f"e{i}", "amount": 1, "category": "Food", "year": 2024, "month": "May",
    }).status_code)
    assert codes == [200] * N
    with TestClient(create_app(pg_engine)) as client:
        rows = client.get("/expenses/new").json()["2024"]["May"]["categories"]["Food"]
    assert len(rows) == N


def test_concurrent_first_income_adds_for_a_month_all_count(pg_engine):
    with TestClient(create_app(pg_engine)) as client:
        client.post("/income/new", json={"amount": 1, "year": 2024, "month": "January"})
    codes = _hammer(pg_engine, lambda c, i: c.post(
        "/income/new", json={"amount": 100, "year": 2024, "month": "February"}).status_code)
    assert codes == [200] * N
    with TestClient(create_app(pg_engine)) as client:
        assert client.get("/income/new").json() == {"2024": {"January": 1.0, "February": 100.0 * N}}

