"""Wire-contract tests for /expenses and /income.

Expected bodies are the legacy Firestore router's responses
(backend/routers/expenseTracker.py), which slice 002 checked in-process
(LEDGER "Backend quirks to respect"). Raw-text assertions pin what the
Android client actually parses: float vs int spelling, key order, and
compact UTF-8 output.
"""
from fastapi.testclient import TestClient

from penny_api.main import create_app

from .conftest import SECRET, register

U = "demo"


def add(client, name, amount, category="Food", year=2024, month="February", user=U):
    r = client.post(f"/expenses/{user}", json={
        "name": name, "amount": amount, "category": category, "year": year, "month": month,
    })
    assert r.status_code == 200, r.text
    assert r.json() == {"message": "Expense added successfully."}


def income(client, amount, year=2024, month="February", user=U):
    r = client.post(f"/income/{user}", json={"amount": amount, "year": year, "month": month})
    assert r.status_code == 200, r.text
    assert r.json() == {"message": "Income added successfully."}


def update(client, old, new, year=2024, month="February", user=U):
    body = {
        "old_name": old[0], "old_amount": old[1], "old_category": old[2],
        "new_name": new[0], "new_amount": new[1], "new_category": new[2],
    }
    return client.put(f"/expenses/{user}", params={"year": year, "month": month}, json=body)


def delete(client, category, name, year=2024, month="February", user=U):
    return client.delete(f"/expenses/{user}", params={
        "year": year, "month": month, "category": category, "name": name,
    })


def detail_400(response, reason):
    assert response.status_code == 400, response.text
    assert response.json() == {"detail": f"404: {reason}"}


# --- GET /expenses ---------------------------------------------------------

def test_a_freshly_onboarded_user_has_an_empty_expenses_document_and_no_finances(client):
    # Onboarding created an empty expenses document (as the legacy router
    # did), so filters echo back; no finances document exists yet.
    assert client.get(f"/expenses/{U}").text == "{}"
    assert client.get(f"/expenses/{U}", params={"year": 2024, "month": "May"}).text == '{"2024":{"May":{}}}'
    assert client.get(f"/income/{U}").text == "{}"
    assert client.get(f"/income/{U}", params={"year": 2024, "month": "May"}).text == "{}"


def test_expenses_nest_in_insertion_order_with_float_amounts_as_compact_utf8(client):
    add(client, "Café", 12.5)
    add(client, "Rent", 7500, category="Rent & Utilities")
    add(client, "Chai", 20, category="Food")
    add(client, "Bus", 30, category="Transport", month="January")
    r = client.get(f"/expenses/{U}")
    assert r.status_code == 200
    assert r.text == (
        '{"2024":{"February":{"categories":{'
        '"Food":[{"name":"Café","amount":12.5},{"name":"Chai","amount":20.0}],'
        '"Rent & Utilities":[{"name":"Rent","amount":7500.0}]}},'
        '"January":{"categories":{"Transport":[{"name":"Bus","amount":30.0}]}}}}'
    )


def test_year_and_month_filters_follow_python_truthiness(client):
    add(client, "Chai", 20, year=2024, month="February")
    add(client, "Bus", 30, year=2023, month="May")
    feb = {"2024": {"February": {"categories": {"Food": [{"name": "Chai", "amount": 20.0}]}}}}
    may = {"2023": {"May": {"categories": {"Food": [{"name": "Bus", "amount": 30.0}]}}}}
    get = lambda **p: client.get(f"/expenses/{U}", params=p).json()  # noqa: E731
    assert get(year=2024) == feb
    assert get(year=2024, month="February") == feb
    assert get(year=2024, month="March") == {"2024": {"March": {}}}
    assert get(year=2030) == {"2030": {}}
    assert get(year=2030, month="March") == {"2030": {"March": {}}}
    # year=0 and month without a year are ignored; an empty month is absent.
    assert get(year=0, month="February") == {**feb, **may}
    assert get(month="February") == {**feb, **may}
    assert get(year=2024, month="") == feb


def test_expenses_are_per_user(make_client):
    alice, bob = make_client("alice"), make_client("bob")
    add(alice, "Chai", 20, user="alice")
    assert bob.get("/expenses/bob").json() == {}
    assert alice.get("/expenses/alice").json() != {}


def test_missing_body_fields_are_422(client):
    r = client.post(f"/expenses/{U}", json={"name": "x", "amount": 1})
    assert r.status_code == 422


# --- income ---------------------------------------------------------------

def test_post_income_adds_and_reports_floats(client):
    income(client, 85000)
    income(client, 1000.5)
    income(client, 500, month="March")
    assert client.get(f"/income/{U}").text == '{"2024":{"February":86000.5,"March":500.0}}'


def test_filtered_month_without_income_is_int_zero(client):
    # Int 0, not 0.0: the legacy wire contract the Android fake also pins.
    income(client, 85000)
    r = client.get(f"/income/{U}", params={"year": 2024, "month": "April"})
    assert r.text == '{"2024":{"April":0}}'
    assert client.get(f"/income/{U}", params={"year": 2030}).text == '{"2030":{}}'
    assert client.get(f"/income/{U}", params={"year": 2030, "month": "May"}).text == '{"2030":{"May":0}}'
    assert client.get(f"/income/{U}", params={"year": 0}).json() == {"2024": {"February": 85000.0}}


def test_income_and_expense_documents_are_independent(client):
    add(client, "Chai", 20)
    assert client.get(f"/income/{U}").json() == {}
    detail_400(client.put(f"/income/{U}/2024/February", params={"amount": 5}), "Finance document not found.")


def test_put_income_takes_a_query_amount_and_adds(client):
    income(client, 100)
    r = client.put(f"/income/{U}/2024/February", params={"amount": 50})
    assert r.json() == {"message": "Income updated successfully."}
    r = client.put(f"/income/{U}/2024/June", params={"amount": 7})
    assert client.get(f"/income/{U}").json() == {"2024": {"February": 150.0, "June": 7.0}}


def test_put_income_with_a_json_body_is_422_like_the_flutter_client_hit(client):
    income(client, 100)
    r = client.put(f"/income/{U}/2024/February", json={"amount": 50})
    assert r.status_code == 422
    assert client.get(f"/income/{U}").json() == {"2024": {"February": 100.0}}


# --- PUT /expenses ----------------------------------------------------------

def test_update_errors_walk_year_month_then_expense(client):
    # Onboarding creates the expenses document (the legacy router did too),
    # so for a signed-in owner the walk starts at the year.
    detail_400(update(client, ("a", 1, "Food"), ("b", 2, "Food")), "Year not found.")
    add(client, "Chai", 20)
    detail_400(update(client, ("a", 1, "Food"), ("b", 2, "Food"), year=2023), "Year not found.")
    detail_400(update(client, ("a", 1, "Food"), ("b", 2, "Food"), month="May"), "Month not found.")
    detail_400(update(client, ("Chai", 21, "Food"), ("b", 2, "Food")), "Expense not found.")
    detail_400(update(client, ("Chai", 20, "Travel"), ("b", 2, "Food")), "Expense not found.")


def test_update_in_place_keeps_position_and_hits_first_match_only(client):
    add(client, "Chai", 20)
    add(client, "Dosa", 80)
    add(client, "Chai", 20)
    r = update(client, ("Chai", 20.0, "Food"), ("Tea", 25, "Food"))
    assert r.json() == {"message": "Expense updated successfully."}
    assert client.get(f"/expenses/{U}").json()["2024"]["February"]["categories"]["Food"] == [
        {"name": "Tea", "amount": 25.0},
        {"name": "Dosa", "amount": 80.0},
        {"name": "Chai", "amount": 20.0},
    ]


def test_update_matches_amounts_by_float_equality(client):
    add(client, "Chai", 12.5)
    assert update(client, ("Chai", 12.50, "Food"), ("Chai", 13, "Food")).status_code == 200
    detail_400(update(client, ("Chai", 12.5, "Food"), ("Chai", 14, "Food")), "Expense not found.")


def test_update_to_another_category_appends_and_drops_the_empty_one(client):
    add(client, "Chai", 20, category="Food")
    add(client, "Metro", 40, category="Transport")
    assert update(client, ("Chai", 20, "Food"), ("Chai", 20, "Transport")).status_code == 200
    assert client.get(f"/expenses/{U}").json() == {"2024": {"February": {"categories": {
        "Transport": [{"name": "Metro", "amount": 40.0}, {"name": "Chai", "amount": 20.0}],
    }}}}


def test_update_missing_query_params_is_422(client):
    add(client, "Chai", 20)
    body = {"old_name": "Chai", "old_amount": 20, "old_category": "Food",
            "new_name": "x", "new_amount": 1, "new_category": "Food"}
    assert client.put(f"/expenses/{U}", json=body).status_code == 422


# --- DELETE /expenses -------------------------------------------------------

def test_delete_removes_every_expense_with_the_name_ignoring_amount(client):
    add(client, "Chai", 20)
    add(client, "Dosa", 80)
    add(client, "Chai", 35)
    r = delete(client, "Food", "Chai")
    assert r.json() == {"message": "Expense deleted successfully."}
    assert client.get(f"/expenses/{U}").json()["2024"]["February"]["categories"] == {
        "Food": [{"name": "Dosa", "amount": 80.0}],
    }


def test_delete_of_an_unknown_name_is_a_lying_200(client):
    add(client, "Chai", 20)
    assert delete(client, "Food", "Nope").json() == {"message": "Expense deleted successfully."}
    assert client.get(f"/expenses/{U}").json() != {}


def test_delete_cascades_empty_keys_but_the_document_survives(client):
    add(client, "Chai", 20, month="February")
    add(client, "Bus", 30, month="March")
    assert delete(client, "Food", "Chai").status_code == 200
    assert client.get(f"/expenses/{U}").json() == {
        "2024": {"March": {"categories": {"Food": [{"name": "Bus", "amount": 30.0}]}}},
    }
    assert delete(client, "Food", "Bus", month="March").status_code == 200
    assert client.get(f"/expenses/{U}").text == "{}"
    # The document still exists, so the error is about the year, not the document.
    detail_400(delete(client, "Food", "Bus", month="March"), "Year not found.")


def test_delete_errors_walk_year_month_category(client):
    detail_400(delete(client, "Food", "x"), "Year not found.")
    add(client, "Chai", 20)
    detail_400(delete(client, "Food", "x", year=2023), "Year not found.")
    detail_400(delete(client, "Food", "x", month="May"), "Month not found.")
    detail_400(delete(client, "Travel", "x"), "Category not found.")


def test_delete_missing_query_params_is_422(client):
    add(client, "Chai", 20)
    r = client.delete(f"/expenses/{U}", params={"year": 2024, "month": "February", "category": "Food"})
    assert r.status_code == 422


# --- persistence --------------------------------------------------------------

def test_data_outlives_the_app_instance(engine):
    with TestClient(create_app(engine, SECRET)) as first:
        token = register(first, U)
        first.headers["Authorization"] = f"Bearer {token}"
        add(first, "Chai", 20)
        income(first, 85000)
    with TestClient(create_app(engine, SECRET)) as second:
        second.headers["Authorization"] = f"Bearer {token}"
        assert second.get(f"/expenses/{U}").json() != {}
        assert second.get(f"/income/{U}").json() == {"2024": {"February": 85000.0}}


def test_health(client):
    assert client.get("/health").json() == {"status": "ok"}


def test_delete_decodes_the_android_clients_form_encoded_query(client):
    # Exactly what ExpenseUrls.deleteExpense sends since backend slice 1.
    add(client, "Café #1 + 50%", 20, category="Food & Dining")
    r = client.delete(
        f"/expenses/{U}?year=2024&month=February&category=Food+%26+Dining&name=Caf%C3%A9+%231+%2B+50%25"
    )
    assert r.status_code == 200, r.text
    assert client.get(f"/expenses/{U}").json() == {}


# --- key order (review of PR #28) ----------------------------------------------

def test_a_category_keeps_its_place_after_its_earliest_expense_is_deleted(client):
    add(client, "Chai", 20, category="Food")
    add(client, "Metro", 40, category="Transport")
    add(client, "Dosa", 80, category="Food")
    assert delete(client, "Food", "Chai").status_code == 200
    r = client.get(f"/expenses/{U}", params={"year": 2024, "month": "February"})
    assert r.text == (
        '{"2024":{"February":{"categories":{'
        '"Food":[{"name":"Dosa","amount":80.0}],'
        '"Transport":[{"name":"Metro","amount":40.0}]}}}}'
    )


def test_a_month_and_year_keep_their_place_after_their_earliest_expense_is_deleted(client):
    add(client, "Chai", 20, year=2024, month="February")
    add(client, "Bus", 30, year=2023, month="May")
    add(client, "Tea", 10, year=2024, month="March")
    add(client, "Dosa", 80, year=2024, month="February")
    assert delete(client, "Food", "Chai").status_code == 200
    assert list(client.get(f"/expenses/{U}").json()) == ["2024", "2023"]
    assert list(client.get(f"/expenses/{U}").json()["2024"]) == ["February", "March"]


def test_a_key_that_empties_and_returns_goes_to_the_end(client):
    add(client, "Chai", 20, category="Food")
    add(client, "Metro", 40, category="Transport")
    assert delete(client, "Food", "Chai").status_code == 200
    add(client, "Dosa", 80, category="Food")
    categories = client.get(f"/expenses/{U}").json()["2024"]["February"]["categories"]
    assert list(categories) == ["Transport", "Food"]


def test_moving_a_months_only_expense_keeps_the_months_place(client):
    add(client, "Chai", 20, month="February")
    add(client, "Bus", 30, month="March")
    assert update(client, ("Chai", 20, "Food"), ("Chai", 20, "Travel")).status_code == 200
    assert list(client.get(f"/expenses/{U}").json()["2024"]) == ["February", "March"]


# --- input bounds (review of PR #28) ---------------------------------------------

def test_non_finite_amounts_are_refused_and_nothing_is_stored(client):
    for body in ('{"name":"x","amount":NaN,"category":"Food","year":2024,"month":"May"}',
                 '{"name":"x","amount":Infinity,"category":"Food","year":2024,"month":"May"}'):
        r = client.post(f"/expenses/{U}", content=body, headers={"content-type": "application/json"})
        assert r.status_code == 422, r.text
    r = client.post(f"/income/{U}", content='{"amount":-Infinity,"year":2024,"month":"May"}',
                    headers={"content-type": "application/json"})
    assert r.status_code == 422
    income(client, 10)
    assert client.put(f"/income/{U}/2024/February", params={"amount": "nan"}).status_code == 422
    assert client.get(f"/expenses/{U}").json() == {}
    assert client.get(f"/income/{U}").json() == {"2024": {"February": 10.0}}


def test_years_beyond_32_bits_round_trip(client):
    add(client, "Chai", 20, year=2**31)
    income(client, 5, year=2**31)
    assert client.get(f"/expenses/{U}", params={"year": 2**31}).json() != {str(2**31): {}}
    assert client.get(f"/income/{U}").json() == {str(2**31): {"February": 5.0}}


def test_items_stay_in_append_order_when_racing_creators_recorded_different_key_seqs(engine, client):
    # The state two concurrent creators of a new category can leave: each
    # row saw no committed key and used its own id as category_seq.
    from sqlalchemy.orm import Session
    from penny_api.models import ExpenseRow

    add(client, "first", 1, category="New")
    with Session(engine) as db:
        first = db.query(ExpenseRow).one()
        racer = ExpenseRow(user_id=U, year=2024, month="February", category="New", name="racer",
                           amount=2, year_seq=first.year_seq, month_seq=first.month_seq, category_seq=0)
        db.add(racer)
        db.flush()
        racer.category_seq = racer.id  # its own id, not the key's
        db.commit()
    add(client, "last", 3, category="New")
    items = client.get(f"/expenses/{U}").json()["2024"]["February"]["categories"]["New"]
    assert [i["name"] for i in items] == ["first", "racer", "last"]
