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
- Keys keep their dict insertion order (see models.py).

Deliberate divergences (LEDGER): an unexpected failure (for example, the
database being down) is a plain 500, where the legacy blanket `except` turned
every exception into a 400 echoing str(e). Non-finite amounts (NaN,
Infinity) are refused with 422; the legacy API stored them and then failed
every later GET for that user.

Writes are race-free: the first-write document marker and income adds are
single atomic upserts, never check-then-insert.
"""
from typing import Annotated, Dict, List, Optional


from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, Field
from sqlalchemy import delete, func, select
from sqlalchemy.dialects import postgresql, sqlite
from sqlalchemy.orm import Session

from .models import EXPENSES_DOC, FINANCES_DOC, ExpenseRow, IncomeRow, LedgerDoc


Amount = Annotated[float, Field(allow_inf_nan=False)]


class Expense(BaseModel):
    name: str
    amount: Amount
    category: str
    year: int
    month: str


class UpdateExpense(BaseModel):
    old_name: str
    old_amount: Amount
    old_category: str
    new_name: str
    new_amount: Amount
    new_category: str


class Income(BaseModel):
    amount: Amount
    year: int
    month: str


def _not_found(reason: str) -> HTTPException:
    return HTTPException(status_code=400, detail=f"404: {reason}")


def _doc_exists(db: Session, user_id: str, doc: str) -> bool:
    return db.get(LedgerDoc, (user_id, doc)) is not None


def _insert(db: Session):
    """The dialect's INSERT, which supports ON CONFLICT (Postgres, SQLite)."""
    return {"postgresql": postgresql.insert, "sqlite": sqlite.insert}[db.get_bind().dialect.name]


def _touch_doc(db: Session, user_id: str, doc: str) -> None:
    db.execute(_insert(db)(LedgerDoc).values(user_id=user_id, doc=doc).on_conflict_do_nothing())


KEY_ORDER = (ExpenseRow.year_seq, ExpenseRow.month_seq, ExpenseRow.category_seq, ExpenseRow.id)


def _expense_rows(db: Session, user_id: str, **filters) -> List[ExpenseRow]:
    query = select(ExpenseRow).filter_by(user_id=user_id, **filters).order_by(*KEY_ORDER)
    return list(db.scalars(query))


def _append_expense(db: Session, user_id: str, year: int, month: str, category: str,
                    name: str, amount: float, keep: Optional[ExpenseRow] = None) -> None:
    """Append to the category's list; new keys go after the existing ones.

    `keep`: a row just removed from this same month, whose year and month
    keys must keep their places even if it was the month's last row.
    """
    row = ExpenseRow(user_id=user_id, year=year, month=month, category=category,
                     name=name, amount=amount, year_seq=0, month_seq=0, category_seq=0)
    db.add(row)
    db.flush()  # assigns row.id, the sequence number of any key this row creates

    def key_seq(column, **key) -> int:
        existing = db.scalar(
            select(func.min(column)).filter_by(user_id=user_id, **key).where(ExpenseRow.id != row.id)
        )
        return row.id if existing is None else existing

    row.year_seq = keep.year_seq if keep else key_seq(ExpenseRow.year_seq, year=year)
    row.month_seq = keep.month_seq if keep else key_seq(ExpenseRow.month_seq, year=year, month=month)
    row.category_seq = key_seq(ExpenseRow.category_seq, year=year, month=month, category=category)


def _expenses_tree(rows: List[ExpenseRow]) -> Dict[str, dict]:
    tree: Dict[str, dict] = {}
    for row in rows:
        months = tree.setdefault(str(row.year), {})
        categories = months.setdefault(row.month, {"categories": {}})["categories"]
        categories.setdefault(row.category, []).append(row)
    # Keys come in key-creation order (the row sort); items within a list are
    # in append order (row id), even if racing creators of the same new key
    # recorded different sequence numbers.
    for months in tree.values():
        for month in months.values():
            for category, items in month["categories"].items():
                month["categories"][category] = [
                    {"name": r.name, "amount": r.amount} for r in sorted(items, key=lambda r: r.id)
                ]
    return tree


def _require_month(db: Session, user_id: str, year: int, month: str) -> None:
    if not _doc_exists(db, user_id, EXPENSES_DOC):
        raise _not_found("Expense document not found.")
    if not _expense_rows(db, user_id, year=year):
        raise _not_found("Year not found.")
    if not _expense_rows(db, user_id, year=year, month=month):
        raise _not_found("Month not found.")


def build_router(session_dependency, owner_dependency) -> APIRouter:
    """`owner_dependency` (B2) admits only the bearer of {user_id}'s token."""
    router = APIRouter(dependencies=[Depends(owner_dependency)])
    db_dep = Depends(session_dependency)

    @router.post("/expenses/{user_id}")
    def add_expense(user_id: str, expense: Expense, db: Session = db_dep):
        _touch_doc(db, user_id, EXPENSES_DOC)
        _append_expense(db, user_id, **expense.model_dump())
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
            db.flush()
            _append_expense(db, user_id, year, month, expense.new_category,
                            expense.new_name, expense.new_amount, keep=match)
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
        # One atomic statement: concurrent first adds for a month both count.
        # Legacy: month_data.get("income", 0) + amount, always a float.
        insert = _insert(db)(IncomeRow).values(user_id=user_id, year=year, month=month, amount=amount)
        db.execute(insert.on_conflict_do_update(
            index_elements=["user_id", "year", "month"],
            set_={"amount": IncomeRow.amount + insert.excluded.amount},
        ))
        db.commit()

    @router.post("/income/{user_id}")
    def add_income(user_id: str, income: Income, db: Session = db_dep):
        _touch_doc(db, user_id, FINANCES_DOC)
        _add_income(db, user_id, income.year, income.month, income.amount)
        return {"message": "Income added successfully."}

    @router.put("/income/{user_id}/{year}/{month}")
    def update_income(user_id: str, year: int, month: str,
                      amount: float = Query(allow_inf_nan=False), db: Session = db_dep):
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
