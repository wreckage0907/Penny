"""B2: accounts, sessions, the onboarding profile, and custom claims.

Replaces Firebase Auth (which the Flutter app used client-side) and the
legacy `routers/onboarding.py`. Maintainer decisions (LEDGER, 2026-12-05):
- JWT bearer tokens (see security.py), revoked via `token_version`.
- Login is resolved on the server from an email OR a username. Profiles are
  readable by their owner only (the legacy GET /onboarding/{username} leaked
  email + phone to anyone).
- Password-reset codes are printed to the server log until an email
  provider is chosen.

Error details are short machine codes ("invalid-credential", …) the Android
client maps onto the texts the screens already show.
"""
import logging
import re
import secrets
import uuid
from typing import Callable, Dict, Optional

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel
from sqlalchemy import delete, select
from sqlalchemy.exc import IntegrityError, InvalidRequestError
from sqlalchemy.orm import Session
from sqlalchemy.orm.exc import ObjectDeletedError

from .models import (
    EXPENSES_DOC, AllocationRow, ExpenseRow, IncomeRow, LearnStateRow, LedgerDoc, ProfileRow,
    ProfilePictureRow, ResetCodeRow, TxMetaRow, UserRow,
)
from .security import Tokens, hash_code, hash_password, verify_password

MIN_PASSWORD = 6  # Firebase's rule, which the app's copy and fakes assume
RESET_TTL_SECONDS = 10 * 60  # FakeAuthService.RESET_TTL_MS
MAX_RESET_ATTEMPTS = 5  # wrong codes before every pending code is dead
# Firebase's requires-recent-login: deleting data or the account needs a
# token minted by a sign-in or reauthentication this recently.
RECENT_LOGIN_SECONDS = 5 * 60
EMAIL = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
# A username is a URL path segment and a Firestore-era collection name.
# "." and ".." would vanish from URL paths (they arrive percent-encoded).
USERNAME = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.-]{1,40}$")
_DUMMY_HASH = hash_password("timing-equaliser")

log = logging.getLogger("uvicorn.error")


def log_reset_code(email: str, code: str) -> None:
    log.warning("DEV ONLY - password reset code for %s: %s", email, code)


class SignUp(BaseModel):
    email: str
    password: str


class Login(BaseModel):
    identifier: str
    password: str


class ChangePassword(BaseModel):
    current_password: str
    new_password: str


class Password(BaseModel):
    password: str


class ResetRequest(BaseModel):
    email: str


class ResetComplete(BaseModel):
    email: str
    code: str
    new_password: str


class Profile(BaseModel):  # legacy schema/onboarding.py User
    first_name: str
    last_name: str
    email: str
    phone: str


class CustomClaimsRequest(BaseModel):
    uid: str
    username: str
    fullName: str


class UpdateCustomClaims(BaseModel):
    username: str
    fullName: str


def _fail(status: int, detail: str) -> HTTPException:
    return HTTPException(status_code=status, detail=detail)


def _claims(user: UserRow) -> Dict[str, str]:
    claims = {}
    if user.username is not None:
        claims["username"] = user.username
    if user.full_name is not None:
        claims["fullName"] = user.full_name
    return claims


def _profile_json(p: ProfileRow, coins: bool = True) -> dict:
    user = {"firstName": p.first_name, "lastName": p.last_name, "email": p.email, "phone": p.phone}
    if coins:
        user["coins"] = p.coins
    return {"user": user}


def delete_user_data(db: Session, user: UserRow) -> None:
    """Everything the legacy DELETE /onboarding removed for a username
    (the profile picture included, B5), plus the B3 state (transaction
    details, allocations, learning progress)."""
    db.execute(delete(LearnStateRow).filter_by(uid=user.uid))
    username = user.username
    if username is None:
        return
    for table, column in ((ProfileRow, "username"), (ExpenseRow, "user_id"), (IncomeRow, "user_id"),
                          (LedgerDoc, "user_id"), (TxMetaRow, "user_id"), (AllocationRow, "user_id"),
                          (ProfilePictureRow, "user_id")):
        db.execute(delete(table).filter_by(**{column: username}))


def build_accounts(
    session_dependency,
    tokens: Tokens,
    clock: Callable[[], float],
    send_reset_code: Callable[[str, str], None] = log_reset_code,
):
    """Returns (router, current_user, require_owner, current_writer): the
    dependencies other routers authenticate with."""
    router = APIRouter()
    db_dep = Depends(session_dependency)
    code_key = tokens.code_key()
    bearer = HTTPBearer(auto_error=False)

    def current_user(
        credentials: Optional[HTTPAuthorizationCredentials] = Depends(bearer),
        db: Session = db_dep,
    ) -> UserRow:
        claims = tokens.read(credentials.credentials) if credentials else None
        user = db.get(UserRow, claims.uid) if claims else None
        if user is None or user.token_version != claims.version:
            raise HTTPException(401, "invalid-token", headers={"WWW-Authenticate": "Bearer"})
        return user

    me_dep = Depends(current_user)

    def recent_login(
        credentials: Optional[HTTPAuthorizationCredentials] = Depends(bearer),
        user: UserRow = me_dep,
    ) -> UserRow:
        """For destructive routes: a stolen (or just old) token is not enough;
        the app reauthenticates with the password first (POST
        /auth/reauthenticate returns a fresh token)."""
        claims = tokens.read(credentials.credentials)  # valid: current_user passed
        if claims is None or clock() - claims.issued_at > RECENT_LOGIN_SECONDS:
            raise _fail(403, "requires-recent-login")
        return user

    recent_dep = Depends(recent_login)

    def require_owner(
        user_id: str, request: Request, user: UserRow = me_dep, db: Session = db_dep,
    ) -> UserRow:
        """For /{user_id} routes: the path must be the caller's own username.
        Writes keep the account row share-locked for the request, so they
        and account deletion serialize (row first, then its data rows, in
        every path): a write never races a deletion into a 500. Reads take
        no lock: a slow download must not hold up a deletion or password
        change."""
        if user.username is None or user.username != user_id:
            raise _fail(403, "forbidden")
        if request.method != "GET":
            lock_current(db, user, shared=True)
        return user

    def current_writer(user: UserRow = me_dep, db: Session = db_dep) -> UserRow:
        """For writes to the caller's own (uid-keyed) rows: the account row
        stays share-locked for the request, as require_owner does for
        writes, so the write and an account deletion serialize."""
        lock_current(db, user, shared=True)
        return user

    def lock_current(db: Session, user: UserRow, shared: bool = False) -> None:
        """Re-read the caller's row FOR UPDATE (FOR SHARE when [shared]):
        account mutations serialize. A concurrent password change/reset
        that bumped the version first, or a deletion, revoked this request's
        token, so it fails like any revoked token."""
        seen = user.token_version
        try:
            db.refresh(user, with_for_update={"read": True} if shared else True)
        except (ObjectDeletedError, InvalidRequestError):
            db.rollback()
            raise HTTPException(401, "invalid-token", headers={"WWW-Authenticate": "Bearer"})
        if user.token_version != seen:
            db.rollback()
            raise HTTPException(401, "invalid-token", headers={"WWW-Authenticate": "Bearer"})

    def session_json(user: UserRow) -> dict:
        return {
            "uid": user.uid, "email": user.display_email,
            "token": tokens.issue(user.uid, user.token_version), "claims": _claims(user),
        }

    def commit_or_conflict(db: Session, detail: str) -> None:
        """A unique constraint lost to a concurrent request is the same 409
        the pre-check gives sequentially, not a 500."""
        try:
            db.commit()
        except IntegrityError:
            db.rollback()
            raise _fail(409, detail)

    def check_new_password(password: str) -> None:
        if len(password) < MIN_PASSWORD:
            raise _fail(400, "weak-password")

    # --- accounts -----------------------------------------------------------

    @router.post("/auth/signup")
    def sign_up(body: SignUp, db: Session = db_dep):
        if not EMAIL.match(body.email):
            raise _fail(400, "invalid-email")
        check_new_password(body.password)
        email = body.email.lower()
        if db.scalars(select(UserRow).filter_by(email=email)).first() is not None:
            raise _fail(409, "email-already-in-use")
        user = UserRow(
            uid=uuid.uuid4().hex, email=email, display_email=body.email,
            password_hash=hash_password(body.password), token_version=0,
        )
        db.add(user)
        commit_or_conflict(db, "email-already-in-use")
        return session_json(user)

    @router.post("/auth/login")
    def login(body: Login, db: Session = db_dep):
        identifier = body.identifier.strip()
        if "@" in identifier:
            user = db.scalars(select(UserRow).filter_by(email=identifier.lower())).first()
        else:
            user = db.scalars(select(UserRow).filter_by(username=identifier)).first()
        # Same work whether or not the account exists.
        ok = verify_password(body.password, user.password_hash if user else _DUMMY_HASH)
        if user is None or not ok:
            raise _fail(401, "invalid-credential")
        return session_json(user)

    @router.get("/auth/me")
    def me(user: UserRow = me_dep):
        return {"uid": user.uid, "email": user.display_email, "claims": _claims(user)}

    @router.post("/auth/password")
    def change_password(body: ChangePassword, user: UserRow = me_dep, db: Session = db_dep):
        lock_current(db, user)
        if not verify_password(body.current_password, user.password_hash):
            raise _fail(401, "invalid-credential")
        check_new_password(body.new_password)
        user.password_hash = hash_password(body.new_password)
        user.token_version += 1
        db.commit()
        # The caller's old token is now revoked; hand back a fresh one.
        return {"token": tokens.issue(user.uid, user.token_version)}

    @router.post("/auth/reauthenticate")
    def reauthenticate(body: Password, user: UserRow = me_dep):
        if not verify_password(body.password, user.password_hash):
            raise _fail(401, "invalid-credential")
        # A fresh token: what the destructive routes accept for 5 minutes.
        return {"ok": True, "token": tokens.issue(user.uid, user.token_version)}

    @router.delete("/auth/me")
    def delete_account(user: UserRow = recent_dep, db: Session = db_dep):
        lock_current(db, user)
        delete_user_data(db, user)
        db.execute(delete(ResetCodeRow).filter_by(uid=user.uid))
        db.delete(user)
        db.commit()
        return {"message": "Account deleted."}

    # --- recovery (v2.1 frame 02) ------------------------------------------------

    def user_by_email(db: Session, email: str, lock: bool = False) -> Optional[UserRow]:
        query = select(UserRow).filter_by(email=email.strip().lower())
        # Locked: concurrent reset calls for one account serialize, so the
        # attempt counter can't be raced past MAX_RESET_ATTEMPTS.
        return db.scalars(query.with_for_update() if lock else query).first()

    @router.post("/auth/reset/request")
    def request_reset(body: ResetRequest, db: Session = db_dep):
        # {"sent": false} for an unknown email: the v2.1 screen says "no such
        # account", which the maintainer-approved design asks for.
        user = user_by_email(db, body.email, lock=True)
        if user is None:
            return {"sent": False}
        for pending in db.scalars(select(ResetCodeRow).filter_by(uid=user.uid)):
            pending.superseded = True
        code = f"{secrets.randbelow(10**6):06d}"
        db.add(ResetCodeRow(
            uid=user.uid, code_hash=hash_code(code_key, user.uid, code),
            expires_at=clock() + RESET_TTL_SECONDS, superseded=False, attempts=0,
        ))
        db.commit()
        send_reset_code(user.display_email, code)
        return {"sent": True}

    @router.post("/auth/reset/complete")
    def complete_reset(body: ResetComplete, db: Session = db_dep):
        user = user_by_email(db, body.email, lock=True)
        pending = list(db.scalars(
            select(ResetCodeRow).filter_by(uid=user.uid).order_by(ResetCodeRow.id)
        )) if user else []
        if not pending:
            return {"result": "invalid-code"}
        wanted = hash_code(code_key, user.uid, body.code.strip())
        hit = next((p for p in reversed(pending) if p.code_hash == wanted), None)
        if hit is None:
            # Brute-force guard: a 6-digit code gets MAX_RESET_ATTEMPTS tries.
            for p in pending:
                p.attempts += 1
                if p.attempts >= MAX_RESET_ATTEMPTS:
                    p.superseded = True
            db.commit()
            return {"result": "invalid-code"}
        if hit.superseded or clock() >= hit.expires_at:
            return {"result": "expired-code"}
        if len(body.new_password) < MIN_PASSWORD:
            return {"result": "weak-password"}
        user.password_hash = hash_password(body.new_password)
        user.token_version += 1  # signs out every existing session
        db.execute(delete(ResetCodeRow).filter_by(uid=user.uid))
        db.commit()
        return {"result": "success"}

    # --- usernames + onboarding profile (legacy /onboarding contract) -------------

    @router.get("/usernames/{username}")
    def username_available(username: str, db: Session = db_dep):
        """Public: sign-up checks availability before creating the account.
        A name onboarding would refuse is never "available", so sign-up stops
        before creating an account it couldn't finish."""
        if not USERNAME.match(username):
            return {"available": False}
        taken = (
            db.get(ProfileRow, username) is not None
            or db.scalars(select(UserRow).filter_by(username=username)).first() is not None
        )
        return {"available": not taken}

    @router.post("/onboarding/{username}")
    def create_profile(username: str, body: Profile, user: UserRow = me_dep, db: Session = db_dep):
        if not USERNAME.match(username):
            raise _fail(400, "invalid-username")
        lock_current(db, user)
        if user.username is not None and user.username != username:
            raise _fail(409, "account-has-username")
        owner = db.scalars(select(UserRow).filter_by(username=username)).first()
        if owner is not None and owner.uid != user.uid:
            raise _fail(409, "username-taken")
        # No autoflush: the lookups below must not flush the username early,
        # so a concurrent claim of it fails at the guarded commit (409), not
        # mid-request (500).
        with db.no_autoflush:
            user.username = username
            profile = db.get(ProfileRow, username) or ProfileRow(username=username, coins=0)
            profile.first_name, profile.last_name = body.first_name, body.last_name
            profile.email, profile.phone = body.email, body.phone
            db.merge(profile)
            # Legacy created an empty `expenses` document at onboarding.
            if db.get(LedgerDoc, (username, EXPENSES_DOC)) is None:
                db.add(LedgerDoc(user_id=username, doc=EXPENSES_DOC))
        commit_or_conflict(db, "username-taken")
        return _profile_json(db.get(ProfileRow, username))

    @router.get("/onboarding/{user_id}")
    def get_profile(user_id: str, _: UserRow = Depends(require_owner), db: Session = db_dep):
        profile = db.get(ProfileRow, user_id)
        if profile is None:
            raise _fail(404, "User not found")
        return _profile_json(profile)

    @router.put("/onboarding/{user_id}")
    def update_profile(user_id: str, body: Profile, _: UserRow = Depends(require_owner), db: Session = db_dep):
        profile = db.get(ProfileRow, user_id)
        if profile is None:
            raise _fail(404, "User not found")
        profile.first_name, profile.last_name = body.first_name, body.last_name
        profile.email, profile.phone = body.email, body.phone
        db.commit()
        return _profile_json(profile, coins=False)  # legacy update omits coins

    @router.delete("/onboarding/{user_id}")
    def delete_profile(
        user_id: str, user: UserRow = Depends(require_owner), __: UserRow = recent_dep, db: Session = db_dep,
    ):
        if db.get(ProfileRow, user_id) is None:
            raise _fail(404, "User not found")
        # Data only; the account itself goes with DELETE /auth/me (the app
        # calls both, in that order, ProfileFlows.deleteAccount).
        delete_user_data(db, user)
        db.commit()
        return {"message": "User and associated data deleted successfully"}

    # --- custom claims (legacy endpoints, now self-only) ----------------------------

    def own_uid(uid: str, user: UserRow) -> None:
        if uid != user.uid:
            raise _fail(403, "forbidden")

    def set_claims(user: UserRow, username: str, full_name: str, db: Session) -> None:
        lock_current(db, user)
        # The username is bound at onboarding; claims cannot point elsewhere.
        if user.username != username:
            raise _fail(409, "username-mismatch")
        user.full_name = full_name
        db.commit()

    @router.post("/set-custom-claims")
    def set_custom_claims(body: CustomClaimsRequest, user: UserRow = me_dep, db: Session = db_dep):
        own_uid(body.uid, user)
        set_claims(user, body.username, body.fullName, db)
        return {"success": True}

    @router.put("/update-custom-claims/{uid}")
    def update_custom_claims(uid: str, body: UpdateCustomClaims, user: UserRow = me_dep, db: Session = db_dep):
        own_uid(uid, user)
        set_claims(user, body.username, body.fullName, db)
        return {"success": True, "message": "Custom claims updated successfully"}

    @router.delete("/delete-custom-claims/{uid}")
    def delete_custom_claims(uid: str, user: UserRow = me_dep, db: Session = db_dep):
        own_uid(uid, user)
        lock_current(db, user)
        # The username stays bound (it is ownership of /{username} data, not
        # just a claim); only the display claim goes.
        user.full_name = None
        db.commit()
        return {"success": True, "message": "Custom claims deleted successfully"}

    return router, current_user, require_owner, current_writer
