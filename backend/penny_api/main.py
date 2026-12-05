"""Penny API on Postgres: the replacement for the Firebase-backed `backend/main.py`.

Run locally (from `backend/`):
    docker compose -f penny_api/docker-compose.yml up -d
    PENNY_JWT_SECRET=… uvicorn penny_api.main:create_app --factory --port 8000

Slice B1 serves `/expenses` and `/income`; B2 adds accounts (`/auth/*`),
the onboarding profile and custom claims, and requires the owner's token on
B1's routes; B3 adds transaction details, allocations and learning progress
(`/meta`, `/allocations`, `/learn/me`); B4 adds Penny AI (`/chat`, Gemini,
`GEMINI_API_KEY` on the server only); B5 adds profile pictures (`/prof`). The
legacy Firebase app keeps serving everything else.

`PENNY_JWT_SECRET` (32+ characters) signs the tokens; the app refuses to
start without it.
"""
import logging
import math
import os
import time
from contextlib import asynccontextmanager
from typing import Callable, Optional

from fastapi import FastAPI, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.engine import Engine
from sqlalchemy.exc import IntegrityError

from .accounts import build_accounts, log_reset_code
from .db import Database, make_engine
from .ledger import build_router
from .models import OWNER_FKS, Base
from .security import Tokens
from . import chat, content, pictures, stocks, user_state

log = logging.getLogger("uvicorn.error")


def create_app(
    engine: Optional[Engine] = None,
    jwt_secret: Optional[str] = None,
    clock: Callable[[], float] = time.time,
    send_reset_code: Callable[[str, str], None] = log_reset_code,
    chat_transport: Optional[chat.Transport] = None,
    chat_model: str = "",
    content_library: Optional[content.Library] = None,
    market_transport: Optional[stocks.Transport] = None,
) -> FastAPI:
    database = Database(engine or make_engine())
    secret = jwt_secret or os.getenv("PENNY_JWT_SECRET", "")
    tokens = Tokens(secret, clock)  # raises on a missing/short secret

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        # No migrations tool yet: the schema is created if missing. Alembic
        # comes in once a deployed database has data worth migrating.
        Base.metadata.create_all(database.engine)
        yield

    app = FastAPI(title="Penny API", lifespan=lifespan)
    accounts, current_user, require_owner, current_writer = build_accounts(
        database.session, tokens, clock, send_reset_code,
    )
    app.include_router(accounts)
    app.include_router(build_router(database.session, require_owner))
    app.include_router(user_state.build_router(database.session, require_owner, current_user, current_writer))
    # B5: profile pictures (/prof), links signed with a key derived from the token secret.
    app.include_router(pictures.build_router(database.session, require_owner, secret, clock))
    # B6: course lessons and practice questions, read-only files shipped with the API.
    app.include_router(content.build_router(current_user, content_library))
    # B7: market data from Yahoo Finance. PENNY_MARKET_DATA=off = /stocks answers 503.
    if market_transport is None:
        market_transport = stocks.transport_from_env()
    app.include_router(stocks.build_router(current_user, market_transport, clock))
    # B4: Penny AI. GEMINI_API_KEY unset = /chat answers 503 chat-unavailable.
    if chat_transport is None:
        chat_transport, env_model = chat.transport_from_env()
        chat_model = chat_model or env_model
    app.include_router(chat.build_router(current_user, chat_transport, chat_model or chat.DEFAULT_MODEL, clock))

    @app.exception_handler(RequestValidationError)
    async def validation_error(_: Request, exc: RequestValidationError):
        # FastAPI's default 422, except that a refused NaN/Infinity input is
        # echoed as a string: JSON cannot carry it, and the default handler
        # would turn the refusal into a 500.
        errors = [
            {**e, "input": repr(e["input"])}
            if isinstance(e.get("input"), float) and not math.isfinite(e["input"]) else e
            for e in exc.errors()
        ]
        return JSONResponse(status_code=422, content={"detail": jsonable_encoder(errors)})

    @app.exception_handler(IntegrityError)
    async def integrity_error(_: Request, exc: IntegrityError):
        # B2: per-user rows reference the account (FK, checked at commit). A
        # write that passed the owner check while the account was being
        # deleted finds it gone at commit: answer like a revoked token.
        # Anything else is a real bug: 500, as before.
        constraint = getattr(getattr(exc.orig, "diag", None), "constraint_name", None)
        # SQLite names no constraint; there every FK is an owner FK.
        sqlite_fk = constraint is None and "FOREIGN KEY constraint failed" in str(exc.orig)
        if constraint in OWNER_FKS or sqlite_fk:
            log.warning("write for a deleted account refused (%s): %s", constraint, exc.orig)
            return JSONResponse(
                status_code=401, content={"detail": "invalid-token"},
                headers={"WWW-Authenticate": "Bearer"},
            )
        raise exc

    @app.get("/health")
    def health():
        return {"status": "ok"}

    return app
