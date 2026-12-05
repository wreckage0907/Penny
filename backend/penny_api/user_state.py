"""B3: the v2.1 state that only had in-memory fakes in the app.

- `/meta/{user_id}`: TransactionMeta, a transaction's Quick Log day,
  subcategory and payment method (artboard frame 07 rows).
- `/allocations/{user_id}`: recorded SIP / goal allocations (frame 08's
  "Actual SIP" counts completed allocations only).
- `/learn/me`: the learning journey (coins, streak, lessons, quiz
  sessions), stored whole as the app's LearnState JSON.

New behaviour (LEDGER "Backend slice B3"): the Flutter app and the legacy
API had none of this. Ownership follows B2: `{user_id}` routes are the
caller's own username (require_owner, which share-locks writes); learning
progress belongs to the account (uid), since it starts before a username
could ever change hands.
"""
import json
from typing import Annotated, Any, Dict, Literal, Optional

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.dialects import postgresql, sqlite
from sqlalchemy.orm import Session

from .models import AllocationRow, LearnStateRow, TxMetaRow, UserRow

# The app sends the current year; this keeps a stray value inside BIGINT
# (and plausible) instead of failing the insert with a 500.
Year = Annotated[int, Field(ge=1, le=9999)]
Month = Annotated[str, Field(min_length=1, max_length=20)]
Text = Annotated[str, Field(min_length=1, max_length=200)]
# The serialized LearnState is a few KB even for a long journey.
MAX_LEARN_STATE_BYTES = 64 * 1024


class TxDetail(BaseModel):
    year: Year
    month: Month
    category: Text
    name: Text
    day: Optional[Annotated[int, Field(ge=1, le=31)]] = None
    subcategory: Optional[Annotated[str, Field(max_length=200)]] = None
    payment: Annotated[str, Field(min_length=1, max_length=40)]


class Allocation(BaseModel):
    kind: Literal["SIP", "GOAL"]
    label: Text
    amount: Annotated[float, Field(allow_inf_nan=False)]
    year: Year
    month: Month


class LearnState(BaseModel):
    state: Dict[str, Any]


def _insert(db: Session):
    return {"postgresql": postgresql.insert, "sqlite": sqlite.insert}[db.get_bind().dialect.name]


def build_router(session_dependency, owner_dependency, me_dependency, writer_dependency) -> APIRouter:
    router = APIRouter()
    db_dep = Depends(session_dependency)
    owner = Depends(owner_dependency)

    # --- transaction details ----------------------------------------------------

    @router.get("/meta/{user_id}", dependencies=[owner])
    def month_details(user_id: str, year: Year, month: Month, db: Session = db_dep):
        rows = db.scalars(select(TxMetaRow).filter_by(user_id=user_id, year=year, month=month))
        return {"entries": [
            {"category": r.category, "name": r.name, "day": r.day,
             "subcategory": r.subcategory, "payment": r.payment}
            for r in rows
        ]}

    @router.put("/meta/{user_id}", dependencies=[owner])
    def put_detail(user_id: str, detail: TxDetail, db: Session = db_dep):
        # One atomic upsert: the last write for an expense wins, never a 500.
        values = detail.model_dump()
        insert = _insert(db)(TxMetaRow).values(user_id=user_id, **values)
        db.execute(insert.on_conflict_do_update(
            index_elements=["user_id", "year", "month", "category", "name"],
            set_={k: insert.excluded[k] for k in ("day", "subcategory", "payment")},
        ))
        db.commit()
        return {"ok": True}

    # --- allocations ----------------------------------------------------------------

    @router.get("/allocations/{user_id}", dependencies=[owner])
    def month_allocations(user_id: str, year: Year, month: Month, db: Session = db_dep):
        rows = db.scalars(
            select(AllocationRow).filter_by(user_id=user_id, year=year, month=month).order_by(AllocationRow.id)
        )
        return {"allocations": [
            {"kind": r.kind, "label": r.label, "amount": r.amount, "year": r.year, "month": r.month}
            for r in rows
        ]}

    @router.post("/allocations/{user_id}", dependencies=[owner])
    def record_allocation(user_id: str, allocation: Allocation, db: Session = db_dep):
        db.add(AllocationRow(user_id=user_id, **allocation.model_dump()))
        db.commit()
        return {"ok": True}

    # --- learning journey -----------------------------------------------------------

    @router.get("/learn/me")
    def learn_state(user: UserRow = Depends(me_dependency), db: Session = db_dep):
        row = db.get(LearnStateRow, user.uid)
        return {"state": row.state if row else None}

    @router.put("/learn/me")
    def put_learn_state(body: LearnState, user: UserRow = Depends(writer_dependency), db: Session = db_dep):
        try:
            # Postgres JSONB refuses NaN/Infinity (a 500 at insert); refuse
            # them here on every backend. Absurd nesting is refused too.
            stored = json.dumps(body.state, allow_nan=False, ensure_ascii=False).encode()
        except (ValueError, RecursionError):
            raise HTTPException(422, "learn-state-not-json")
        if len(stored) > MAX_LEARN_STATE_BYTES:  # UTF-8 bytes, as stored
            raise HTTPException(413, "learn-state-too-large")
        insert = _insert(db)(LearnStateRow).values(uid=user.uid, state=body.state)
        db.execute(insert.on_conflict_do_update(
            index_elements=["uid"], set_={"state": insert.excluded.state},
        ))
        db.commit()
        return {"ok": True}

    return router
