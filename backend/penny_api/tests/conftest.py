"""Every test runs against in-memory SQLite, and also against Postgres when
PENNY_TEST_DATABASE_URL points at a throwaway database (its tables are
dropped and recreated per test). Example:

    PENNY_TEST_DATABASE_URL=postgresql+psycopg://penny:penny@localhost:5432/penny_test pytest
"""
import os

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.pool import StaticPool

from penny_api.main import create_app
from penny_api.models import Base

BACKENDS = ["sqlite"] + (["postgres"] if os.getenv("PENNY_TEST_DATABASE_URL") else [])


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
def client(engine):
    with TestClient(create_app(engine)) as client:
        yield client
