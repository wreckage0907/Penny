"""Penny API on Postgres: the replacement for the Firebase-backed `backend/main.py`.

Run locally (from `backend/`):
    docker compose -f penny_api/docker-compose.yml up -d
    uvicorn penny_api.main:app --port 8000

Slice 1 serves `/expenses` and `/income` only. The legacy Firebase app keeps
serving everything else until later slices port it.
"""
import math
from contextlib import asynccontextmanager
from typing import Optional

from fastapi import FastAPI, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.engine import Engine

from .db import Database, make_engine
from .ledger import build_router
from .models import Base


def create_app(engine: Optional[Engine] = None) -> FastAPI:
    database = Database(engine or make_engine())

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        # No migrations tool yet: the schema is created if missing. Alembic
        # comes in once a deployed database has data worth migrating.
        Base.metadata.create_all(database.engine)
        yield

    app = FastAPI(title="Penny API", lifespan=lifespan)
    app.include_router(build_router(database.session))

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

    @app.get("/health")
    def health():
        return {"status": "ok"}

    return app


app = create_app()
