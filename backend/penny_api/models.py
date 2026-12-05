"""Relational schema replacing the Firestore `expenses` / `finances` documents.

Firestore kept one nested document per user:
  {user}/expenses  = {year: {month: {"categories": {category: [{name, amount}]}}}}
  {user}/finances  = {year: {month: {"income": amount}}}
Here each expense is a row and each month's income is a row. Nested JSON is
rebuilt on read in row-id order, so keys appear in insertion order (what the
Android fakes, and the screens tested against them, assume).

`ledger_docs` records that a user's Firestore document has been created.
The legacy API distinguishes "document not found" (never written) from an
empty document (everything deleted), and the wire contract keeps that.

Amounts are DOUBLE PRECISION, not NUMERIC: the contract serialises them as
JSON floats (85000.0), and PUT /expenses matches stored amounts with float
equality, exactly like the Python float it replaces.
"""
from sqlalchemy import BigInteger, Float, Integer, String, UniqueConstraint
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column

EXPENSES_DOC = "expenses"
FINANCES_DOC = "finances"


class Base(DeclarativeBase):
    pass


class LedgerDoc(Base):
    __tablename__ = "ledger_docs"

    user_id: Mapped[str] = mapped_column(String, primary_key=True)
    doc: Mapped[str] = mapped_column(String, primary_key=True)


class ExpenseRow(Base):
    __tablename__ = "expenses"

    id: Mapped[int] = mapped_column(
        BigInteger().with_variant(Integer, "sqlite"), primary_key=True, autoincrement=True
    )
    user_id: Mapped[str] = mapped_column(String, index=True)
    year: Mapped[int] = mapped_column(Integer)
    month: Mapped[str] = mapped_column(String)
    category: Mapped[str] = mapped_column(String)
    name: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))


class IncomeRow(Base):
    __tablename__ = "incomes"
    __table_args__ = (UniqueConstraint("user_id", "year", "month"),)

    id: Mapped[int] = mapped_column(
        BigInteger().with_variant(Integer, "sqlite"), primary_key=True, autoincrement=True
    )
    user_id: Mapped[str] = mapped_column(String, index=True)
    year: Mapped[int] = mapped_column(Integer)
    month: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))
