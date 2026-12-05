"""B6: course lessons and practice questions (backend/penny_api/content.py)."""
import json
import re

import pytest

from penny_api import content

UNITS = ["1_personal_finance", "2_banking_and_accounts", "3_credit_and_debt_management"]
# The chapter slugs the app asks for (android core/LearnProgress.kt McqChapters).
APP_CHAPTERS = [
    "introduction_to_personal_finance", "setting_financial_goals",
    "budgeting_and_expense_tracking", "online_and_mobile_banking",
]


@pytest.fixture
def anon(make_client):
    return make_client()


def test_every_route_needs_a_signed_in_token(anon):
    for path in ("/subfolder", "/get-file/1_personal_finance/1_1",
                 "/get-file/1_personal_finance/titles", "/generate_questions/setting_financial_goals"):
        assert anon.get(path).status_code == 401, path
        assert anon.get(path, headers={"Authorization": "Bearer nope"}).status_code == 401, path


def test_the_units_are_listed_in_order_like_the_legacy_subfolder_route(client):
    assert client.get("/subfolder").json() == {"title": UNITS}


def test_a_lesson_is_served_as_its_markdown(client):
    r = client.get("/get-file/1_personal_finance/1_3")
    assert r.status_code == 200
    expected = (content.CONTENT_DIR / "courses" / "1_personal_finance" / "1_3.md").read_text(encoding="utf-8")
    assert r.json() == {"content": expected}
    assert expected.startswith("# Lesson 3: ")


def test_titles_are_each_lessons_heading_in_lesson_order(client):
    r = client.get("/get-file/2_banking_and_accounts/titles")
    assert r.status_code == 200
    titles = r.json()["titles"]
    assert len(titles) == 8
    assert titles[:2] == ["How banks work", "Savings accounts"]  # FakeCourseContent.SAMPLE
    for n, title in enumerate(titles, start=1):
        lesson = client.get(f"/get-file/2_banking_and_accounts/2_{n}").json()["content"]
        assert lesson.startswith(f"# Lesson {n}: {title}\n")


@pytest.mark.parametrize("path", [
    "/get-file/1_personal_finance/1_99",
    "/get-file/9_nothing/9_1",
    "/get-file/9_nothing/titles",
    "/get-file/1_personal_finance/1_1.md",
    "/get-file/1_personal_finance/..%2F..%2Fquestions",
    "/get-file/..%2Fcontent/questions",
    "/get-file/1_personal_finance/%2E%2E",
    "/get-file/1_personal_finance/" + "a" * 81,
])
def test_anything_else_is_not_found_never_a_file_outside_the_lessons(client, path):
    r = client.get(path)
    assert r.status_code == 404, (path, r.status_code, r.text)
    assert "content" not in r.text


def test_questions_come_in_the_legacy_generate_questions_shape(client):
    r = client.get("/generate_questions/introduction_to_personal_finance", params={"num_question": 3})
    assert r.status_code == 200
    body = r.json()
    assert list(body) == ["Introduction to Personal Finance"]
    questions = body["Introduction to Personal Finance"]
    # num_question is ignored, as the legacy route did after generation.
    assert list(questions) == [f"question_{i}" for i in range(1, 11)]
    first = questions["question_1"]
    assert first == {
        "question": "What is the main goal of a budget?",
        "options": ["A) To spend more each month", "B) To plan how money is earned and spent",
                    "C) To avoid paying taxes", "D) To borrow money easily"],
        "ans": "B",
        "hint": "Think about planning ahead.",
    }


@pytest.mark.parametrize("chapter", ["nope", "Introduction_To_Personal_Finance", "display"])
def test_an_unknown_chapter_is_the_legacy_400(client, chapter):
    r = client.get(f"/generate_questions/{chapter}")
    assert (r.status_code, r.json()) == (400, {"detail": "Invalid chapter"})


def test_the_bank_covers_every_chapter_the_app_asks_for_with_well_formed_questions():
    library = content.Library()
    assert set(APP_CHAPTERS) <= set(library.chapters)
    for slug, entry in library.chapters.items():
        assert entry["display"] and entry["questions"], slug
        for q in entry["questions"]:
            assert set(q) == {"question", "options", "ans", "hint"}, slug
            assert [o[:3] for o in q["options"]] == ["A) ", "B) ", "C) ", "D) "], slug
            assert q["ans"] in "ABCD" and len(q["ans"]) == 1, slug


def test_every_unit_has_eight_lessons_with_a_lesson_heading():
    library = content.Library()
    assert list(library.units) == UNITS
    for unit, lessons in library.units.items():
        prefix = unit.split("_")[0]
        assert sorted(lessons) == sorted(f"{prefix}_{n}" for n in range(1, 9)), unit
        assert all(re.match(r"# Lesson \d+: .+", text) for text in lessons.values()), unit


def test_a_library_orders_lessons_numerically_and_falls_back_without_a_heading(tmp_path):
    unit = tmp_path / "courses" / "4_investing"
    unit.mkdir(parents=True)
    for n in (1, 2, 10):
        (unit / f"4_{n}.md").write_text(f"intro\n# Lesson {n}: Topic {n}\nbody\n", encoding="utf-8")
    (unit / "4_3.md").write_text("no heading at all\n", encoding="utf-8")
    (unit / "4_4.md").write_text("# Plain heading  \n", encoding="utf-8")
    (unit / "notes.md").write_text("# Not a lesson\n", encoding="utf-8")
    (tmp_path / "courses" / "bad name").mkdir()
    (tmp_path / "courses" / "stray.md").write_text("# x\n", encoding="utf-8")
    library = content.Library(tmp_path)
    assert list(library.units) == ["4_investing"]
    assert library.titles("4_investing") == ["Topic 1", "Topic 2", "Lesson 3", "Plain heading", "Topic 10"]
    assert library.lesson("4_investing", "notes") == "# Not a lesson\n"
    assert library.chapters == {}


def test_an_empty_library_serves_nothing(tmp_path, engine, clock):
    from fastapi.testclient import TestClient
    from penny_api.main import create_app
    from .conftest import SECRET, register

    app = create_app(engine, SECRET, clock, lambda *_: None, content_library=content.Library(tmp_path))
    with TestClient(app) as c:
        c.headers["Authorization"] = f"Bearer {register(c, 'erin')}"
        assert c.get("/subfolder").json() == {"title": []}
        assert c.get("/get-file/1_personal_finance/1_1").status_code == 404
        assert c.get("/generate_questions/setting_financial_goals").status_code == 400


def test_the_question_bank_is_valid_json_on_disk():
    json.loads((content.CONTENT_DIR / "questions.json").read_text(encoding="utf-8"))


def test_a_bad_file_dropped_in_is_skipped_never_a_crash_or_a_500(tmp_path):
    """OC review (PR #34, Low): a non-UTF-8 lesson or a malformed bank used
    to stop the whole API from starting; a "4_²" lesson made /titles 500."""
    unit = tmp_path / "courses" / "4_investing"
    unit.mkdir(parents=True)
    (unit / "4_1.md").write_text("# Lesson 1: Fine\n", encoding="utf-8")
    (unit / "4_2.md").write_bytes(b"# Lesson 2: caf\xe9\n")  # latin-1, not UTF-8
    (unit / "4_².md").write_text("# Lesson 3: Superscript\n", encoding="utf-8")
    good = {"question": "q", "options": ["A) a"], "ans": "A", "hint": "h"}
    (tmp_path / "questions.json").write_text(json.dumps({
        "ok": {"display": "Ok", "questions": [good]},
        "no_display": {"questions": [good]},
        "bad_question": {"display": "Bad", "questions": [{"question": "q"}]},
        "not_a_list": {"display": "X", "questions": "nope"},
    }), encoding="utf-8")
    library = content.Library(tmp_path)
    assert library.titles("4_investing") == ["Fine"]
    assert library.lesson("4_investing", "4_2") is None
    assert list(library.chapters) == ["ok"]

    (tmp_path / "questions.json").write_text("{not json", encoding="utf-8")
    assert content.Library(tmp_path).chapters == {}
    (tmp_path / "questions.json").write_text("[]", encoding="utf-8")
    assert content.Library(tmp_path).chapters == {}
