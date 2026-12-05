"""`/expenses` and `/income` on Postgres, keeping the legacy wire contract.

Mirrors backend/routers/expenseTracker.py response for response. The Android
`ExpenseService` (slice 002) and the screens built on its fakes depend on
these behaviours (docs/migration/LEDGER.md, "Backend quirks to respect"):

- Not-found errors are 400 with detail "404: <reason>". The legacy handlers
  raised 404 inside a blanket `except` that re-raised everything as 400.
- `year=0` and an empty `month` count as absent filters (Python truthiness).
  A month filter without a year is ignored.
- POST /income and PUT /income both ADD to the stored amount. PUT takes
  `amount` as a query parameter.
- GET /income reports int 0 for a filtered month with no income. (The v2.1
  app reads it leniently, so the old int-income wipe is retired there, but
  the wire contract keeps the int, as the Android fake does.)
- DELETE removes every expense with that name in the category (amount is
  ignored), answers 200 even when nothing matched, and empty
  category/month/year keys disappear.
- PUT /expenses updates the first expense matching name AND amount (float
  equality). Moving it to another category appends it there.

Deliberate divergence: an unexpected failure (for example, the database being
down) is a plain 500. The legacy blanket `except` turned every exception,
including internal ones, into a 400 that echoed str(e).
"""
from typing import Dict, List, Optional

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel
from sqlalchemy import delete, select
from sqlalchemy.orm import Session

from .models import EXPENSES_DOC, FINANCES_DOC, ExpenseRow, IncomeRow, LedgerDoc


class Expense(BaseModel):
    name: str
    amount: float
    category: str
    year: int
    month: str


class UpdateExpense(BaseModel):
    old_name: str
    old_amount: float
    old_category: str
    new_name: str
    new_amount: float
    new_category: str


class Income(BaseModel):
    amount: float
    year: int
    month: str


def _not_found(reason: str) -> HTTPException:
    return HTTPException(status_code=400, detail=f"404: {reason}")


def _doc_exists(db: Session, user_id: str, doc: str) -> bool:
    return db.get(LedgerDoc, (user_id, doc)) is not None


def _touch_doc(db: Session, user_id: str, doc: str) -> None:
    if not _doc_exists(db, user_id, doc):
        db.add(LedgerDoc(user_id=user_id, doc=doc))


def _expense_rows(db: Session, user_id: str, **filters) -> List[ExpenseRow]:
    query = select(ExpenseRow).filter_by(user_id=user_id, **filters).order_by(ExpenseRow.id)
    return list(db.scalars(query))


def _expenses_tree(rows: List[ExpenseRow]) -> Dict[str, dict]:
    tree: Dict[str, dict] = {}
    for row in rows:
        months = tree.setdefault(str(row.year), {})
        categories = months.setdefault(row.month, {"categories": {}})["categories"]
        categories.setdefault(row.category, []).append({"name": row.name, "amount": row.amount})
    return tree


def _require_month(db: Session, user_id: str, year: int, month: str) -> None:
    if not _doc_exists(db, user_id, EXPENSES_DOC):
        raise _not_found("Expense document not found.")
    if not _expense_rows(db, user_id, year=year):
        raise _not_found("Year not found.")
    if not _expense_rows(db, user_id, year=year, month=month):
        raise _not_found("Month not found.")


def build_router(session_dependency) -> APIRouter:
    router = APIRouter()
    db_dep = Depends(session_dependency)

    @router.post("/expenses/{user_id}")
    def add_expense(user_id: str, expense: Expense, db: Session = db_dep):
        _touch_doc(db, user_id, EXPENSES_DOC)
        db.add(ExpenseRow(user_id=user_id, **expense.model_dump()))
        db.commit()
        return {"message": "Expense added successfully."}

    @router.put("/expenses/{user_id}")
    def update_expense(user_id: str, expense: UpdateExpense, year: int, month: str, db: Session = db_dep):
        _require_month(db, user_id, year, month)
        candidates = _expense_rows(
            db, user_id, year=year, month=month, category=expense.old_category,
            name=expense.old_name,
        )
        match = next((r for r in candidates if r.amount == expense.old_amount), None)
        if match is None:
            raise _not_found("Expense not found.")
        if expense.old_category == expense.new_category:
            match.name, match.amount = expense.new_name, expense.new_amount
        else:
            # Legacy: removed from the old list, appended to the new one.
            db.delete(match)
            db.add(ExpenseRow(
                user_id=user_id, year=year, month=month, category=expense.new_category,
                name=expense.new_name, amount=expense.new_amount,
            ))
        db.commit()
        return {"message": "Expense updated successfully."}

    @router.get("/expenses/{user_id}")
    def get_expenses(user_id: str, year: Optional[int] = None, month: Optional[str] = None, db: Session = db_dep):
        if not _doc_exists(db, user_id, EXPENSES_DOC):
            return {}
        if not year:
            return _expenses_tree(_expense_rows(db, user_id))
        months = _expenses_tree(_expense_rows(db, user_id, year=year)).get(str(year), {})
        if not month:
            return {str(year): months}
        return {str(year): {month: months.get(month, {})}}

    @router.delete("/expenses/{user_id}")
    def delete_expense(user_id: str, year: int, month: str, category: str, name: str, db: Session = db_dep):
        _require_month(db, user_id, year, month)
        if not _expense_rows(db, user_id, year=year, month=month, category=category):
            raise _not_found("Category not found.")
        db.execute(delete(ExpenseRow).filter_by(
            user_id=user_id, year=year, month=month, category=category, name=name,
        ))
        db.commit()
        return {"message": "Expense deleted successfully."}

    def _add_income(db: Session, user_id: str, year: int, month: str, amount: float) -> None:
        row = db.scalars(
            select(IncomeRow).filter_by(user_id=user_id, year=year, month=month).with_for_update()
        ).first()
        if row is None:
            # Legacy: month_data.get("income", 0) + amount — always a float.
            db.add(IncomeRow(user_id=user_id, year=year, month=month, amount=0 + amount))
        else:
            row.amount = row.amount + amount
        db.commit()

    @router.post("/income/{user_id}")
    def add_income(user_id: str, income: Income, db: Session = db_dep):
        _touch_doc(db, user_id, FINANCES_DOC)
        _add_income(db, user_id, income.year, income.month, income.amount)
        return {"message": "Income added successfully."}

    @router.put("/income/{user_id}/{year}/{month}")
    def update_income(user_id: str, year: int, month: str, amount: float, db: Session = db_dep):
        if not _doc_exists(db, user_id, FINANCES_DOC):
            raise _not_found("Finance document not found.")
        _add_income(db, user_id, year, month, amount)
        return {"message": "Income updated successfully."}

    @router.get("/income/{user_id}")
    def get_income(user_id: str, year: Optional[int] = None, month: Optional[str] = None, db: Session = db_dep):
        if not _doc_exists(db, user_id, FINANCES_DOC):
            return {}
        query = select(IncomeRow).filter_by(user_id=user_id).order_by(IncomeRow.id)
        stored: Dict[str, Dict[str, float]] = {}
        for row in db.scalars(query):
            stored.setdefault(str(row.year), {})[row.month] = row.amount
        if not year:
            return stored
        months = stored.get(str(year), {})
        if not month:
            return {str(year): months}
        # A month with no income entry reports int 0, not 0.0 (wire contract).
        return {str(year): {month: months.get(month, 0)}}

    return router
