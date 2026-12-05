"""Database wiring for the Postgres-backed Penny API.

`PENNY_DATABASE_URL` picks the database (any SQLAlchemy URL). The default
points at the docker-compose Postgres in this directory. Tests override it
with an in-memory SQLite engine or a throwaway Postgres database.
"""
import os
from typing import Iterator

from sqlalchemy import create_engine
from sqlalchemy.engine import Engine
from sqlalchemy.orm import Session, sessionmaker

DEFAULT_URL = "postgresql+psycopg://penny:penny@localhost:5432/penny"


def make_engine(url: str = "") -> Engine:
    return create_engine(url or os.getenv("PENNY_DATABASE_URL", DEFAULT_URL))


class Database:
    """One engine + session factory per app instance (tests build their own)."""

    def __init__(self, engine: Engine):
        self.engine = engine
        self._sessions = sessionmaker(bind=engine, expire_on_commit=False)

    def session(self) -> Iterator[Session]:
        with self._sessions() as session:
            yield session
