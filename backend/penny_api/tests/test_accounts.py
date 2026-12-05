"""B2 accounts: sign-up/login, JWT sessions, ownership, onboarding profile,
custom claims, password change, re-auth, deletion, and recovery."""
import pytest
from fastapi.testclient import TestClient

from penny_api.main import create_app
from penny_api.security import TOKEN_TTL_SECONDS, Tokens

from .conftest import PASSWORD, SECRET, register


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


def signup(c, email="ana@penny.app", password=PASSWORD):
    return c.post("/auth/signup", json={"email": email, "password": password})


def login(c, identifier, password=PASSWORD):
    return c.post("/auth/login", json={"identifier": identifier, "password": password})


# --- sign-up / login ------------------------------------------------------------

def test_signup_returns_a_session_with_no_claims_yet(make_client):
    c = make_client()
    r = signup(c, "Ana@Penny.app")
    assert r.status_code == 200
    body = r.json()
    assert body["email"] == "Ana@Penny.app" and body["claims"] == {} and len(body["uid"]) == 32
    me = c.get("/auth/me", headers=bearer(body["token"])).json()
    assert me == {"uid": body["uid"], "email": "Ana@Penny.app", "claims": {}}


@pytest.mark.parametrize("email,password,status,detail", [
    ("not-an-email", PASSWORD, 400, "invalid-email"),
    ("ana@penny.app", "12345", 400, "weak-password"),
])
def test_signup_validation(make_client, email, password, status, detail):
    r = signup(make_client(), email, password)
    assert (r.status_code, r.json()) == (status, {"detail": detail})


def test_signup_emails_are_case_insensitive(make_client):
    c = make_client()
    assert signup(c, "ana@penny.app").status_code == 200
    r = signup(c, "ANA@penny.app")
    assert (r.status_code, r.json()) == (409, {"detail": "email-already-in-use"})


def test_login_by_email_or_username_returns_the_claims(make_client):
    c = make_client()
    register(c, "ana", email="Ana@Penny.app")
    for identifier in ("ana@penny.app", " ANA@PENNY.APP ", "ana"):
        r = login(c, identifier)
        assert r.status_code == 200, identifier
        assert r.json()["claims"] == {"username": "ana", "fullName": "Ana User"}
        assert r.json()["email"] == "Ana@Penny.app"


@pytest.mark.parametrize("identifier,password", [
    ("ana", "wrong-password"), ("ana@penny.app", "wrong-password"),
    ("nobody", PASSWORD), ("nobody@penny.app", PASSWORD), ("", PASSWORD),
])
def test_login_failures_are_one_indistinguishable_401(make_client, identifier, password):
    c = make_client()
    register(c, "ana")
    r = login(c, identifier, password)
    assert (r.status_code, r.json()) == (401, {"detail": "invalid-credential"})


def test_username_logins_are_case_sensitive_like_the_paths_they_own(make_client):
    c = make_client()
    register(c, "ana")
    assert login(c, "Ana").status_code == 401


# --- tokens ------------------------------------------------------------------------

@pytest.mark.parametrize("headers", [
    {}, {"Authorization": "Bearer nonsense"}, {"Authorization": "Basic abc"},
])
def test_missing_or_malformed_tokens_are_401(make_client, headers):
    r = make_client().get("/auth/me", headers=headers)
    assert (r.status_code, r.json()) == (401, {"detail": "invalid-token"})
    assert r.headers["www-authenticate"] == "Bearer"


def test_tokens_expire_after_their_ttl(make_client, clock):
    c = make_client("ana")
    assert c.get("/auth/me").status_code == 200
    clock.now += TOKEN_TTL_SECONDS
    assert c.get("/auth/me").status_code == 401


def test_a_token_signed_with_another_secret_is_401(make_client, clock):
    c = make_client("ana")
    uid = c.get("/auth/me").json()["uid"]
    forged = Tokens("another-secret-0123456789abcdef0123456789", clock).issue(uid, 0)
    assert make_client().get("/auth/me", headers=bearer(forged)).status_code == 401


def test_the_app_refuses_a_short_or_missing_secret(engine):
    with pytest.raises(ValueError):
        create_app(engine, "too-short")


# --- ownership of /{username} routes ------------------------------------------

def test_b1_routes_need_the_owners_token(make_client):
    ana, bob, anon = make_client("ana"), make_client("bob"), make_client()
    assert ana.get("/expenses/ana").status_code == 200
    for path in ("/expenses/ana", "/income/ana"):
        assert anon.get(path).status_code == 401
        r = bob.get(path)
        assert (r.status_code, r.json()) == (403, {"detail": "forbidden"})
    r = bob.post("/expenses/ana", json={
        "name": "x", "amount": 1, "category": "Food", "year": 2024, "month": "May",
    })
    assert r.status_code == 403
    assert ana.get("/expenses/ana").json() == {}


def test_an_account_without_a_username_owns_nothing(make_client):
    c = make_client()
    token = signup(c).json()["token"]
    assert c.get("/expenses/ana", headers=bearer(token)).status_code == 403


# --- usernames + onboarding --------------------------------------------------------

def test_username_availability_is_public(make_client):
    anon = make_client()
    assert anon.get("/usernames/ana").json() == {"available": True}
    register(make_client(), "ana")
    assert anon.get("/usernames/ana").json() == {"available": False}


def test_onboarding_creates_the_legacy_profile_document(make_client):
    c = make_client()
    token = signup(c).json()["token"]
    r = c.post("/onboarding/ana", headers=bearer(token), json={
        "first_name": "Ana", "last_name": "Rao", "email": "ana@penny.app", "phone": "+91 1",
    })
    doc = {"user": {"firstName": "Ana", "lastName": "Rao", "email": "ana@penny.app", "phone": "+91 1", "coins": 0}}
    assert (r.status_code, r.json()) == (200, doc)
    assert c.get("/onboarding/ana", headers=bearer(token)).json() == doc
    assert c.get("/auth/me", headers=bearer(token)).json()["claims"] == {"username": "ana"}


def test_a_username_belongs_to_one_account_and_an_account_to_one_username(make_client):
    c = make_client()
    register(c, "ana")
    other = signup(c, "eve@penny.app").json()["token"]
    profile = {"first_name": "E", "last_name": "V", "email": "eve@penny.app", "phone": ""}
    r = c.post("/onboarding/ana", headers=bearer(other), json=profile)
    assert (r.status_code, r.json()) == (409, {"detail": "username-taken"})
    assert c.post("/onboarding/eve", headers=bearer(other), json=profile).status_code == 200
    r = c.post("/onboarding/eve2", headers=bearer(other), json=profile)
    assert (r.status_code, r.json()) == (409, {"detail": "account-has-username"})


@pytest.mark.parametrize("username", ["a b", "a%2Fb", "x" * 41, "ä"])
def test_onboarding_rejects_usernames_that_cannot_be_a_path_segment(make_client, username):
    c = make_client()
    token = signup(c).json()["token"]
    r = c.post(f"/onboarding/{username}", headers=bearer(token), json={
        "first_name": "A", "last_name": "B", "email": "a@b.co", "phone": "",
    })
    assert r.status_code in (400, 404)  # 404: the router never matched (%2F)
    assert c.get("/auth/me", headers=bearer(token)).json()["claims"] == {}


def test_profiles_are_owner_only(make_client):
    make_client("ana")
    bob = make_client("bob")
    assert bob.get("/onboarding/ana").status_code == 403
    assert bob.put("/onboarding/ana", json={
        "first_name": "x", "last_name": "x", "email": "x", "phone": "x",
    }).status_code == 403
    assert bob.delete("/onboarding/ana").status_code == 403


def test_profile_update_returns_the_legacy_body_without_coins(make_client):
    ana = make_client("ana")
    r = ana.put("/onboarding/ana", json={
        "first_name": "Ana", "last_name": "Rao", "email": "new@penny.app", "phone": "9",
    })
    assert r.json() == {"user": {"firstName": "Ana", "lastName": "Rao", "email": "new@penny.app", "phone": "9"}}
    assert ana.get("/onboarding/ana").json()["user"]["coins"] == 0


def test_deleting_the_profile_drops_the_data_but_keeps_the_account(make_client):
    ana = make_client("ana")
    ana.post("/expenses/ana", json={"name": "x", "amount": 1, "category": "F", "year": 2024, "month": "May"})
    ana.post("/income/ana", json={"amount": 5, "year": 2024, "month": "May"})
    r = ana.delete("/onboarding/ana")
    assert r.json() == {"message": "User and associated data deleted successfully"}
    assert ana.get("/onboarding/ana").status_code == 404
    assert ana.get("/expenses/ana").json() == {}
    assert ana.get("/income/ana").json() == {}
    assert ana.get("/auth/me").status_code == 200


# --- custom claims ---------------------------------------------------------------------

def test_claims_endpoints_act_on_your_own_uid_and_username_only(make_client):
    ana = make_client("ana")
    uid = ana.get("/auth/me").json()["uid"]
    r = ana.post("/set-custom-claims", json={"uid": "someone-else", "username": "ana", "fullName": "X"})
    assert (r.status_code, r.json()) == (403, {"detail": "forbidden"})
    r = ana.put(f"/update-custom-claims/{uid}", json={"username": "bob", "fullName": "X"})
    assert (r.status_code, r.json()) == (409, {"detail": "username-mismatch"})
    r = ana.put(f"/update-custom-claims/{uid}", json={"username": "ana", "fullName": "Ana Rao"})
    assert r.json() == {"success": True, "message": "Custom claims updated successfully"}
    assert ana.get("/auth/me").json()["claims"] == {"username": "ana", "fullName": "Ana Rao"}
    r = ana.delete(f"/delete-custom-claims/{uid}")
    assert r.json() == {"success": True, "message": "Custom claims deleted successfully"}
    assert ana.get("/auth/me").json()["claims"] == {"username": "ana"}


# --- password change, re-auth, deletion ----------------------------------------------------

def test_change_password_revokes_old_tokens_and_returns_a_new_one(make_client):
    ana = make_client("ana")
    old = ana.headers["Authorization"]
    r = ana.post("/auth/password", json={"current_password": "nope", "new_password": "newpass1"})
    assert (r.status_code, r.json()) == (401, {"detail": "invalid-credential"})
    r = ana.post("/auth/password", json={"current_password": PASSWORD, "new_password": "12345"})
    assert (r.status_code, r.json()) == (400, {"detail": "weak-password"})
    r = ana.post("/auth/password", json={"current_password": PASSWORD, "new_password": "newpass1"})
    assert r.status_code == 200
    assert make_client().get("/auth/me", headers={"Authorization": old}).status_code == 401
    assert make_client().get("/auth/me", headers=bearer(r.json()["token"])).status_code == 200
    assert login(ana, "ana", "newpass1").status_code == 200
    assert login(ana, "ana").status_code == 401


def test_reauthenticate(make_client):
    ana = make_client("ana")
    reply = ana.post("/auth/reauthenticate", json={"password": PASSWORD}).json()
    assert set(reply) == {"ok", "token"} and reply["ok"] is True
    # The fresh token is a working session token for the same account.
    assert ana.get("/auth/me", headers={"Authorization": f"Bearer {reply['token']}"}).status_code == 200
    assert ana.post("/auth/reauthenticate", json={"password": "nope"}).status_code == 401


def test_deleting_needs_a_recent_login_like_firebase(make_client, clock):
    """A stolen or old token can't wipe the account: deleting the data or
    the account needs a token from a sign-in or reauthentication in the
    last 5 minutes (Firebase's requires-recent-login)."""
    ana = make_client("ana")
    ana.post("/expenses/ana", json={"name": "x", "amount": 1, "category": "F", "year": 2024, "month": "May"})
    clock.now += 5 * 60 + 1
    for r in (ana.delete("/onboarding/ana"), ana.delete("/auth/me")):
        assert r.status_code == 403 and r.json() == {"detail": "requires-recent-login"}
    assert ana.get("/expenses/ana").json() != {}  # nothing was deleted
    fresh = ana.post("/auth/reauthenticate", json={"password": PASSWORD}).json()["token"]
    ana.headers["Authorization"] = f"Bearer {fresh}"
    assert ana.delete("/onboarding/ana").status_code == 200
    assert ana.delete("/auth/me").status_code == 200
    bob = make_client("bob")
    clock.now += 5 * 60  # exactly 5 minutes after signing in is still recent
    assert bob.delete("/auth/me").status_code == 200


def test_deleting_the_account_cascades_and_frees_the_email_and_username(make_client):
    ana = make_client("ana")
    ana.post("/expenses/ana", json={"name": "x", "amount": 1, "category": "F", "year": 2024, "month": "May"})
    assert ana.delete("/auth/me").json() == {"message": "Account deleted."}
    assert ana.get("/auth/me").status_code == 401
    anon = make_client()
    assert login(anon, "ana").status_code == 401
    assert anon.get("/usernames/ana").json() == {"available": True}
    again = make_client("ana")  # same email + username sign up again
    assert again.get("/expenses/ana").json() == {}


def test_the_apps_delete_sequence_works_end_to_end(make_client):
    # ProfileFlows.deleteAccount: DELETE /onboarding, DELETE claims, DELETE /auth/me.
    ana = make_client("ana")
    uid = ana.get("/auth/me").json()["uid"]
    assert ana.delete("/onboarding/ana").status_code == 200
    assert ana.delete(f"/delete-custom-claims/{uid}").status_code == 200
    assert ana.delete("/auth/me").status_code == 200


# --- recovery ----------------------------------------------------------------------------

def request_code(c, sent_codes, email="ana@penny.app"):
    assert c.post("/auth/reset/request", json={"email": email}).json() == {"sent": True}
    return sent_codes[-1][1]


def complete(c, code, new_password="newpass1", email="ana@penny.app"):
    return c.post("/auth/reset/complete", json={
        "email": email, "code": code, "new_password": new_password,
    }).json()["result"]


def test_reset_for_an_unknown_email_says_so_and_sends_nothing(make_client, sent_codes):
    r = make_client().post("/auth/reset/request", json={"email": "nobody@penny.app"})
    assert r.json() == {"sent": False}
    assert sent_codes == []


def test_reset_success_signs_out_everywhere_and_consumes_the_code(make_client, sent_codes):
    ana = make_client("ana")
    anon = make_client()
    code = request_code(anon, sent_codes, "ANA@penny.app")
    assert len(code) == 6 and code.isdigit()
    assert sent_codes[-1][0] == "ana@penny.app"
    assert complete(anon, code) == "success"
    assert ana.get("/auth/me").status_code == 401
    assert login(anon, "ana", "newpass1").status_code == 200
    assert complete(anon, code) == "invalid-code"


def test_reset_codes_expire_and_are_superseded(make_client, sent_codes, clock):
    make_client("ana")
    anon = make_client()
    first = request_code(anon, sent_codes)
    second = request_code(anon, sent_codes)
    if first != second:
        assert complete(anon, first) == "expired-code"
    clock.now += 10 * 60
    assert complete(anon, second) == "expired-code"
    third = request_code(anon, sent_codes)
    assert complete(anon, third) == "success"


def test_a_weak_new_password_keeps_the_code_usable(make_client, sent_codes):
    make_client("ana")
    anon = make_client()
    code = request_code(anon, sent_codes)
    assert complete(anon, code, "12345") == "weak-password"
    assert complete(anon, code) == "success"


def test_five_wrong_codes_kill_the_pending_code(make_client, sent_codes):
    make_client("ana")
    anon = make_client()
    code = request_code(anon, sent_codes)
    wrong = "000000" if code != "000000" else "111111"
    for _ in range(5):
        assert complete(anon, wrong) == "invalid-code"
    assert complete(anon, code) == "expired-code"


def test_reset_for_an_unknown_email_completes_as_invalid(make_client):
    assert complete(make_client(), "123456", email="nobody@penny.app") == "invalid-code"


def test_malformed_usernames_are_never_available(make_client):
    """Onboarding refuses them, so sign-up must stop before creating an
    account it couldn't finish (PR #29 review)."""
    c = make_client()
    # ("." and ".." never reach the route: URLs normalise them away; the
    # Android client refuses them before asking.)
    for bad in ["has space", "a@b", "ä", "x" * 41]:
        assert c.get(f"/usernames/{bad}").json() == {"available": False}, bad
    assert c.get("/usernames/fine_name.1").json() == {"available": True}


def test_reset_codes_are_stored_as_a_keyed_digest():
    from penny_api.security import Tokens, hash_code
    import hashlib
    a = Tokens("a" * 32, lambda: 0.0).code_key()
    b = Tokens("b" * 32, lambda: 0.0).code_key()
    assert hash_code(a, "uid", "123456") != hash_code(b, "uid", "123456")
    assert hash_code(a, "uid", "123456") != hashlib.sha256(b"uid:123456").hexdigest()
    assert a != b"a" * 32  # derived, not the JWT secret itself


def test_dot_usernames_are_refused_even_percent_encoded(make_client):
    c = make_client()
    token = c.post("/auth/signup", json={"email": "dots@penny.app", "password": "penny123"}).json()["token"]
    for name in ["%2E", "%2E%2E"]:
        r = c.post(f"/onboarding/{name}", headers={"Authorization": f"Bearer {token}"}, json={
            "first_name": "a", "last_name": "b", "email": "e", "phone": ""})
        assert r.status_code == 400 and r.json() == {"detail": "invalid-username"}, name
        assert c.get(f"/usernames/{name}").json() == {"available": False}


def test_data_rows_need_a_live_account_on_every_backend(engine, app):
    """The owner FKs hold on SQLite too (PRAGMA foreign_keys)."""
    import pytest
    from sqlalchemy.exc import IntegrityError
    from sqlalchemy.orm import Session
    from penny_api.models import ExpenseRow
    with TestClient(app):  # app startup creates the tables
        pass
    with Session(engine) as db:
        db.add(ExpenseRow(user_id="nobody", year=2024, month="May", category="Food", name="x",
                          amount=1.0, year_seq=1, month_seq=1, category_seq=1))
        with pytest.raises(IntegrityError):
            db.commit()


def test_a_sqlite_foreign_key_failure_is_a_401_like_postgres(app):
    """SQLite names no constraint; its FK errors map to 401 too."""
    import asyncio
    import sqlite3
    from sqlalchemy.exc import IntegrityError
    handler = app.exception_handlers[IntegrityError]
    fk = IntegrityError("INSERT", {}, sqlite3.IntegrityError("FOREIGN KEY constraint failed"))
    assert asyncio.run(handler(None, fk)).status_code == 401
    other = IntegrityError("INSERT", {}, sqlite3.IntegrityError("UNIQUE constraint failed: users.email"))
    with pytest.raises(IntegrityError):
        asyncio.run(handler(None, other))
