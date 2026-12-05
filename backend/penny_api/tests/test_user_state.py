"""B3: transaction details, allocations and the learning journey (the
v2.1 state the app kept in in-memory fakes)."""
import pytest

from .conftest import PASSWORD

MAY = {"year": 2024, "month": "May"}


def detail(name="BigBasket", category="Food & Dining", day=18, sub="Groceries", payment="UPI", **month):
    return {**MAY, **month, "category": category, "name": name, "day": day,
            "subcategory": sub, "payment": payment}


# --- transaction details -------------------------------------------------------

def test_details_round_trip_per_month(make_client):
    ana = make_client("ana")
    assert ana.get("/meta/ana", params=MAY).json() == {"entries": []}
    assert ana.put("/meta/ana", json=detail()).json() == {"ok": True}
    ana.put("/meta/ana", json=detail("Metro Pass", "Transport & Metro", 3, None, "Card"))
    ana.put("/meta/ana", json=detail("June thing", month="June"))
    entries = ana.get("/meta/ana", params=MAY).json()["entries"]
    assert sorted(entries, key=lambda e: e["name"]) == [
        {"category": "Food & Dining", "name": "BigBasket", "day": 18, "subcategory": "Groceries", "payment": "UPI"},
        {"category": "Transport & Metro", "name": "Metro Pass", "day": 3, "subcategory": None, "payment": "Card"},
    ]
    assert len(ana.get("/meta/ana", params={"year": 2024, "month": "June"}).json()["entries"]) == 1


def test_a_second_put_for_the_same_expense_replaces_its_details(make_client):
    ana = make_client("ana")
    ana.put("/meta/ana", json=detail(day=18, payment="UPI"))
    ana.put("/meta/ana", json=detail(day=None, sub=None, payment="Cash"))
    assert ana.get("/meta/ana", params=MAY).json()["entries"] == [
        {"category": "Food & Dining", "name": "BigBasket", "day": None, "subcategory": None, "payment": "Cash"},
    ]


def test_the_same_name_in_another_category_is_another_expense(make_client):
    ana = make_client("ana")
    ana.put("/meta/ana", json=detail(category="Food & Dining", payment="UPI"))
    ana.put("/meta/ana", json=detail(category="Shopping", payment="Card"))
    assert len(ana.get("/meta/ana", params=MAY).json()["entries"]) == 2


@pytest.mark.parametrize("change", [
    {"day": 0}, {"day": 32}, {"payment": ""}, {"name": ""}, {"category": ""}, {"year": 0},
    {"year": 10_000}, {"month": ""}, {"name": "x" * 201},
])
def test_details_are_validated(make_client, change):
    ana = make_client("ana")
    assert ana.put("/meta/ana", json={**detail(), **change}).status_code == 422
    assert ana.get("/meta/ana", params=MAY).json() == {"entries": []}


# --- allocations ---------------------------------------------------------------------

def allocation(kind="SIP", label="Monthly SIP", amount=17000.0, **month):
    return {"kind": kind, "label": label, "amount": amount, **MAY, **month}


def test_allocations_come_back_in_recording_order_per_month(make_client):
    ana = make_client("ana")
    assert ana.get("/allocations/ana", params=MAY).json() == {"allocations": []}
    assert ana.post("/allocations/ana", json=allocation()).json() == {"ok": True}
    ana.post("/allocations/ana", json=allocation("GOAL", "Emergency Fund", 2500))
    ana.post("/allocations/ana", json=allocation(month="June"))
    ana.post("/allocations/ana", json=allocation(amount=1000))  # a second SIP adds, never replaces
    assert ana.get("/allocations/ana", params=MAY).json() == {"allocations": [
        allocation(), allocation("GOAL", "Emergency Fund", 2500.0), allocation(amount=1000.0),
    ]}


@pytest.mark.parametrize("change", [
    {"kind": "LOAN"}, {"label": ""}, {"amount": "NaN"}, {"amount": "Infinity"}, {"year": 0},
])
def test_allocations_are_validated(make_client, change):
    ana = make_client("ana")
    r = ana.post("/allocations/ana", content=__import__("json").dumps({**allocation(), **change}),
                 headers={"Content-Type": "application/json"})
    assert r.status_code == 422, r.text
    assert ana.get("/allocations/ana", params=MAY).json() == {"allocations": []}


# --- ownership -------------------------------------------------------------------------

@pytest.mark.parametrize("method, path, kwargs", [
    ("GET", "/meta/ana", {"params": MAY}),
    ("PUT", "/meta/ana", {"json": detail()}),
    ("GET", "/allocations/ana", {"params": MAY}),
    ("POST", "/allocations/ana", {"json": allocation()}),
])
def test_details_and_allocations_are_owner_only(make_client, method, path, kwargs):
    make_client("ana")
    bob = make_client("bob")
    assert bob.request(method, path, **kwargs).status_code == 403
    assert make_client().request(method, path, **kwargs).status_code == 401


# --- learning journey -------------------------------------------------------------------

JOURNEY = {
    "coins": 240, "streakDays": 5,
    "completed": [{"unit": "Personal Finance", "index": 0}, {"unit": "Personal Finance", "index": 1}],
    "lastActiveDay": "2026-12-05",
    "savedSession": {"unit": "Personal Finance", "total": 5,
                     "answers": [{"questionIndex": 0, "optionIndex": 2, "correct": True}]},
}


def test_a_new_account_has_no_learning_state(make_client):
    assert make_client("ana").get("/learn/me").json() == {"state": None}


def test_the_learning_state_is_stored_whole_and_replaced_whole(make_client):
    ana = make_client("ana")
    assert ana.put("/learn/me", json={"state": JOURNEY}).json() == {"ok": True}
    assert ana.get("/learn/me").json() == {"state": JOURNEY}
    ana.put("/learn/me", json={"state": {"coins": 265}})
    assert ana.get("/learn/me").json() == {"state": {"coins": 265}}


def test_learning_state_is_per_account(make_client):
    ana, bob = make_client("ana"), make_client("bob")
    ana.put("/learn/me", json={"state": JOURNEY})
    assert bob.get("/learn/me").json() == {"state": None}


def test_learning_state_needs_a_token(make_client):
    anon = make_client()
    assert anon.get("/learn/me").status_code == 401
    assert anon.put("/learn/me", json={"state": {}}).status_code == 401


@pytest.mark.parametrize("body", [{"state": [1, 2]}, {"state": "x"}, {"state": None}, {}])
def test_the_learning_state_must_be_an_object(make_client, body):
    assert make_client("ana").put("/learn/me", json=body).status_code == 422


def test_an_oversized_learning_state_is_refused(make_client):
    ana = make_client("ana")
    r = ana.put("/learn/me", json={"state": {"pad": "x" * (64 * 1024)}})
    assert r.status_code == 413 and r.json() == {"detail": "learn-state-too-large"}
    assert ana.get("/learn/me").json() == {"state": None}


# --- deletion ----------------------------------------------------------------------------

def _fill(c, username):
    c.put(f"/meta/{username}", json=detail())
    c.post(f"/allocations/{username}", json=allocation())
    c.put("/learn/me", json={"state": JOURNEY})


def _empty(c, username):
    return (c.get(f"/meta/{username}", params=MAY).json() == {"entries": []}
            and c.get(f"/allocations/{username}", params=MAY).json() == {"allocations": []}
            and c.get("/learn/me").json() == {"state": None})


def test_deleting_the_profile_drops_the_b3_state_too(make_client):
    ana = make_client("ana")
    _fill(ana, "ana")
    assert ana.delete("/onboarding/ana").status_code == 200
    # The account stays (it can still read its uid-keyed state) …
    assert ana.get("/learn/me").json() == {"state": None}
    # … and onboarding again with the same username finds nothing.
    ana.post("/onboarding/ana", json={"first_name": "A", "last_name": "R", "email": "e", "phone": ""})
    assert _empty(ana, "ana")


def test_deleting_the_account_drops_the_b3_state_for_the_next_owner(make_client):
    ana = make_client("ana")
    _fill(ana, "ana")
    assert ana.delete("/auth/me").status_code == 200
    again = make_client("ana")
    assert _empty(again, "ana")


def test_an_account_without_a_username_can_be_deleted_with_its_learning_state(engine, make_client):
    from sqlalchemy import select
    from sqlalchemy.orm import Session
    from penny_api.models import LearnStateRow
    anon = make_client()
    token = anon.post("/auth/signup", json={"email": "half@penny.app", "password": PASSWORD}).json()["token"]
    half = make_client(token=token)
    half.put("/learn/me", json={"state": {"coins": 25}})
    assert half.delete("/auth/me").status_code == 200
    with Session(engine) as db:
        assert db.scalars(select(LearnStateRow)).all() == []


@pytest.mark.parametrize("row", ["meta", "allocation", "learn"])
def test_b3_rows_need_a_live_account_on_every_backend(engine, app, row):
    from fastapi.testclient import TestClient
    from sqlalchemy.exc import IntegrityError
    from sqlalchemy.orm import Session
    from penny_api.models import AllocationRow, LearnStateRow, TxMetaRow
    with TestClient(app):
        pass
    orphan = {
        "meta": TxMetaRow(user_id="nobody", year=2024, month="May", category="F", name="x", payment="UPI"),
        "allocation": AllocationRow(user_id="nobody", year=2024, month="May", kind="SIP", label="x", amount=1.0),
        "learn": LearnStateRow(uid="nobody", state={}),
    }[row]
    with Session(engine) as db:
        db.add(orphan)
        with pytest.raises(IntegrityError):
            db.commit()


@pytest.mark.parametrize("path", ["/meta/ana", "/allocations/ana"])
@pytest.mark.parametrize("params", [{"year": 0, "month": "May"}, {"year": 2024}, {"month": "May"}, {"year": "x", "month": "May"}])
def test_month_reads_need_a_valid_year_and_month(make_client, path, params):
    assert make_client("ana").get(path, params=params).status_code == 422


@pytest.mark.parametrize("leaf", ["NaN", "Infinity", "-Infinity"])
def test_a_learning_state_with_non_finite_numbers_is_refused_not_a_500(make_client, leaf):
    # Python clients can send these (JSON can't); Postgres JSONB would refuse them at insert.
    ana = make_client("ana")
    r = ana.put("/learn/me", content=f'{{"state": {{"coins": 1, "x": {leaf}}}}}',
                headers={"Content-Type": "application/json"})
    assert r.status_code == 422 and r.json() == {"detail": "learn-state-not-json"}, r.text
    assert ana.get("/learn/me").json() == {"state": None}


def test_the_size_cap_counts_utf8_bytes_not_escaped_ascii(make_client):
    ana = make_client("ana")
    state = {"note": "é" * 30_000}  # 60 KB in UTF-8, 180 KB as \\u-escaped ASCII
    assert ana.put("/learn/me", json={"state": state}).status_code == 200
    assert ana.get("/learn/me").json() == {"state": state}
