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
from typing import Optional

from sqlalchemy import JSON, BigInteger, Boolean, Float, ForeignKey, Integer, LargeBinary, String, UniqueConstraint
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column

EXPENSES_DOC = "expenses"
FINANCES_DOC = "finances"


class Base(DeclarativeBase):
    pass


# B2: per-user rows reference the owning account, so deleting it removes
# them, and a write racing the deletion can't leave orphans for whoever
# claims the username next. Deferred: onboarding binds the username and adds
# the profile and ledger doc in one flush, in any order.
def _owner_fk(table: str) -> ForeignKey:
    return ForeignKey(
        "users.username", ondelete="CASCADE", deferrable=True, initially="DEFERRED",
        name=f"{table}_owner_fkey",
    )


# The constraints a write racing account deletion can trip (main.py turns
# exactly these into 401; any other integrity error stays a 500).
OWNER_FKS = frozenset(
    f"{t}_owner_fkey" for t in (
        "ledger_docs", "expenses", "incomes", "profiles", "reset_codes",
        "tx_meta", "allocations", "learn_states", "profile_pictures",
    )
)


class LedgerDoc(Base):
    __tablename__ = "ledger_docs"

    user_id: Mapped[str] = mapped_column(String, _owner_fk("ledger_docs"), primary_key=True)
    doc: Mapped[str] = mapped_column(String, primary_key=True)


# 64-bit everywhere; SQLite's INTEGER is already 64-bit (and must stay plain
# INTEGER for rowid aliasing). Years too: the legacy API took any Python int.
BigId = BigInteger().with_variant(Integer, "sqlite")


class ExpenseRow(Base):
    __tablename__ = "expenses"
    # Never reuse a deleted row's id on SQLite: ids double as key sequence numbers.
    __table_args__ = {"sqlite_autoincrement": True}

    id: Mapped[int] = mapped_column(BigId, primary_key=True, autoincrement=True)
    user_id: Mapped[str] = mapped_column(String, _owner_fk("expenses"), index=True)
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
    user_id: Mapped[str] = mapped_column(String, _owner_fk("incomes"), index=True)
    year: Mapped[int] = mapped_column(BigId)
    month: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))


# --- B2: accounts -----------------------------------------------------------
# Replaces Firebase Auth (accounts, custom claims) and the Firestore
# `{username}/user` document. A user picks a username at onboarding; until
# then `username` is NULL. Claims = {username, fullName} as the Flutter app
# read them from Firebase custom claims.


class UserRow(Base):
    __tablename__ = "users"

    uid: Mapped[str] = mapped_column(String, primary_key=True)
    email: Mapped[str] = mapped_column(String, unique=True)  # lower-cased
    display_email: Mapped[str] = mapped_column(String)  # as typed at sign-up
    password_hash: Mapped[str] = mapped_column(String)
    # Bumped on password change/reset and deletion: older JWTs stop working.
    token_version: Mapped[int] = mapped_column(Integer, default=0)
    username: Mapped[Optional[str]] = mapped_column(String, unique=True, nullable=True)
    full_name: Mapped[Optional[str]] = mapped_column(String, nullable=True)


class ProfileRow(Base):
    """The legacy `{username}/user` document: {"user": {firstName, …, coins}}."""
    __tablename__ = "profiles"

    username: Mapped[str] = mapped_column(String, _owner_fk("profiles"), primary_key=True)
    first_name: Mapped[str] = mapped_column(String)
    last_name: Mapped[str] = mapped_column(String)
    email: Mapped[str] = mapped_column(String)
    phone: Mapped[str] = mapped_column(String)
    coins: Mapped[int] = mapped_column(Integer, default=0)


class ResetCodeRow(Base):
    __tablename__ = "reset_codes"
    __table_args__ = {"sqlite_autoincrement": True}

    id: Mapped[int] = mapped_column(BigId, primary_key=True, autoincrement=True)
    uid: Mapped[str] = mapped_column(
        String, ForeignKey("users.uid", ondelete="CASCADE", deferrable=True, initially="DEFERRED",
                           name="reset_codes_owner_fkey"), index=True,
    )
    code_hash: Mapped[str] = mapped_column(String)
    expires_at: Mapped[float] = mapped_column(Float(precision=53))
    superseded: Mapped[bool] = mapped_column(Boolean, default=False)
    attempts: Mapped[int] = mapped_column(Integer, default=0)  # wrong codes tried


# --- B3: v2.1 state that had only in-memory fakes -----------------------------
# New behaviour (the Flutter app had none of it): the Quick Log day /
# subcategory / payment of a transaction, recorded SIP / goal allocations,
# and the learning journey. Per-user like the ledger: deleting the account
# (or its data, DELETE /onboarding) removes them.


class TxMetaRow(Base):
    """TransactionMeta: display details keyed like the expense they describe.

    Keyed by name, as the legacy ledger identifies expenses (DELETE takes a
    name). Deleting an expense leaves its row behind, as the in-memory fake
    did: re-adding the same name in the same month shows the old details.
    """
    __tablename__ = "tx_meta"

    user_id: Mapped[str] = mapped_column(String, _owner_fk("tx_meta"), primary_key=True)
    year: Mapped[int] = mapped_column(BigId, primary_key=True)
    month: Mapped[str] = mapped_column(String, primary_key=True)
    category: Mapped[str] = mapped_column(String, primary_key=True)
    name: Mapped[str] = mapped_column(String, primary_key=True)
    day: Mapped[Optional[int]] = mapped_column(Integer, nullable=True)
    subcategory: Mapped[Optional[str]] = mapped_column(String, nullable=True)
    payment: Mapped[str] = mapped_column(String)


class AllocationRow(Base):
    __tablename__ = "allocations"
    __table_args__ = {"sqlite_autoincrement": True}

    id: Mapped[int] = mapped_column(BigId, primary_key=True, autoincrement=True)  # insertion order
    user_id: Mapped[str] = mapped_column(String, _owner_fk("allocations"), index=True)
    year: Mapped[int] = mapped_column(BigId)
    month: Mapped[str] = mapped_column(String)
    kind: Mapped[str] = mapped_column(String)  # "SIP" | "GOAL"
    label: Mapped[str] = mapped_column(String)
    amount: Mapped[float] = mapped_column(Float(precision=53))


class LearnStateRow(Base):
    """The app's LearnState, stored whole: the rules live in the app
    (LearnRules) and the server only keeps each account's latest copy.
    Keyed by account, not username: progress is the person's."""
    __tablename__ = "learn_states"

    uid: Mapped[str] = mapped_column(
        String, ForeignKey("users.uid", ondelete="CASCADE", deferrable=True, initially="DEFERRED",
                           name="learn_states_owner_fkey"), primary_key=True,
    )
    state: Mapped[dict] = mapped_column(JSON().with_variant(JSONB(), "postgresql"))


class ProfilePictureRow(Base):
    """B5: the account's profile picture (one per username), replacing the
    Firebase Storage blob under profile/{username}/. Stored in Postgres: a
    downscaled avatar is tens of KB, and it goes with the account.

    [version] is random per upload, so a signed link to a replaced (or a
    previous owner's) picture never shows the new one."""
    __tablename__ = "profile_pictures"

    user_id: Mapped[str] = mapped_column(String, _owner_fk("profile_pictures"), primary_key=True)
    content_type: Mapped[str] = mapped_column(String)
    data: Mapped[bytes] = mapped_column(LargeBinary)
    version: Mapped[str] = mapped_column(String)
