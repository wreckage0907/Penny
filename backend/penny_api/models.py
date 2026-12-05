"""Relational schema replacing the Firestore `expenses` / `finances` documents.

Firestore kept one nested document per user:
  {user}/expenses  = {year: {month: {"categories": {category: [{name, amount}]}}}}
  {user}/finances  = {year: {month: {"income": amount}}}
Here each expense is a row and each month's income is a row. Nested JSON is
rebuilt on read with keys in insertion order (what the Android fakes, and
the screens tested against them, assume).

`ledger_docs` records that a user's Firestore document has been created.
The legacy API distinguishes "document not found" (never written) from an
empty document (everything deleted), and the wire contract keeps that.

Key order: each expense row carries the sequence number at which its year,
month and category KEYS were created (the id of the row that created them),
so a key keeps its place while it has rows, like a Python dict key, even
after its earliest row is deleted. A key that empties and comes back is
appended at the end, as re-inserting a dict key would be. Income months are
never deleted, so row-id order already is key-creation order.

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


# 64-bit everywhere; SQLite's INTEGER is already 64-bit (and must stay plain
# INTEGER for rowid aliasing). Years too: the legacy API took any Python int.
BigId = BigInteger().with_variant(Integer, "sqlite")


class ExpenseRow(Base):
    __tablename__ = "expenses"
    # Never reuse a deleted row's id on SQLite: ids double as key sequence numbers.
    __table_args__ = {"sqlite_autoincrement": True}

    id: Mapped[int] = mapped_column(BigId, primary_key=True, autoincrement=True)
    user_id: Mapped[str] = mapped_column(String, index=True)
    year: Mapped[int] = mapped_column(BigId)
    month: Mapped[str] = mapped_column(String)
    category: Mapped[str] = mapped_column(String)
    name: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))
    year_seq: Mapped[int] = mapped_column(BigId)
    month_seq: Mapped[int] = mapped_column(BigId)
    category_seq: Mapped[int] = mapped_column(BigId)


class IncomeRow(Base):
    __tablename__ = "incomes"
    __table_args__ = (UniqueConstraint("user_id", "year", "month"), {"sqlite_autoincrement": True})

    id: Mapped[int] = mapped_column(BigId, primary_key=True, autoincrement=True)
    user_id: Mapped[str] = mapped_column(String, index=True)
    year: Mapped[int] = mapped_column(BigId)
    month: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))
