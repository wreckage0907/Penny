"""Every test runs against in-memory SQLite, and also against Postgres when
PENNY_TEST_DATABASE_URL points at a throwaway database (its tables are
dropped and recreated per test). Example:

    PENNY_TEST_DATABASE_URL=postgresql+psycopg://penny:penny@localhost:5432/penny_test pytest
"""
import os
from contextlib import ExitStack

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.pool import StaticPool

from penny_api.main import create_app
from penny_api.models import Base

BACKENDS = ["sqlite"] + (["postgres"] if os.getenv("PENNY_TEST_DATABASE_URL") else [])
SECRET = "test-only-secret-0123456789abcdef0123456789"
PASSWORD = "penny123"


class Clock:
    """Injectable time: tests move it to expire reset codes and tokens."""

    def __init__(self):
        self.now = 1_800_000_000.0

    def __call__(self) -> float:
        return self.now


@pytest.fixture(params=BACKENDS)
def engine(request):
    if request.param == "sqlite":
        engine = create_engine(
            "sqlite://", connect_args={"check_same_thread": False}, poolclass=StaticPool
        )
    else:
        engine = create_engine(os.environ["PENNY_TEST_DATABASE_URL"])
        Base.metadata.drop_all(engine)
    yield engine
    Base.metadata.drop_all(engine)
    engine.dispose()


@pytest.fixture
def clock():
    return Clock()


@pytest.fixture
def sent_codes():
    """(email, code) pairs the app would have emailed."""
    return []


def offline_market(ticker, params):
    """Tests never reach Yahoo: /stocks answers 502 unless a test scripts the market."""
    raise ConnectionError("network is off in tests")


@pytest.fixture
def app(engine, clock, sent_codes):
    return create_app(engine, SECRET, clock, lambda email, code: sent_codes.append((email, code)),
                      market_transport=offline_market)


def register(client: TestClient, username: str, email: str = "", password: str = PASSWORD) -> str:
    """Sign up + onboard + claims, the app's sign-up flow. Returns the token."""
    email = email or f"{username}@penny.app"
    r = client.post("/auth/signup", json={"email": email, "password": password})
    assert r.status_code == 200, r.text
    token = r.json()["token"]
    auth = {"Authorization": f"Bearer {token}"}
    r = client.post(f"/onboarding/{username}", headers=auth, json={
        "first_name": username.title(), "last_name": "User", "email": email, "phone": "",
    })
    assert r.status_code == 200, r.text
    r = client.post("/set-custom-claims", headers=auth, json={
        "uid": client.get("/auth/me", headers=auth).json()["uid"],
        "username": username, "fullName": f"{username.title()} User",
    })
    assert r.status_code == 200, r.text
    return token


@pytest.fixture
def make_client(app):
    """make_client() → anonymous client; make_client("alice") → signed in as alice."""
    with ExitStack() as stack:
        def make(username: str = "", token: str = "") -> TestClient:
            client = stack.enter_context(TestClient(app))
            if username and not token:
                token = register(client, username)
            if token:
                client.headers["Authorization"] = f"Bearer {token}"
            return client
        yield make


@pytest.fixture
def client(make_client):
    """Signed in as "demo", the user every B1 contract test acts as."""
    return make_client("demo")
