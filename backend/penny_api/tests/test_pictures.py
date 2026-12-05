"""B5: profile pictures on /prof (backend/penny_api/pictures.py)."""
from urllib.parse import parse_qs, urlsplit

import pytest

from penny_api import pictures

from .conftest import register

JPEG = b"\xff\xd8\xff\xe0" + b"\x00\x10JFIF\x00" + b"j" * 64
PNG = b"\x89PNG\r\n\x1a\n" + b"p" * 64
GIF = b"GIF89a" + b"g" * 32
WEBP = b"RIFF\x24\x00\x00\x00WEBPVP8 " + b"w" * 32


def put(c, user, data, **headers):
    return c.put(f"/prof/{user}", content=data, headers=headers)


def image(anon, url):
    """Fetch a picture link the way the image loader does: no token."""
    parts = urlsplit(url)
    return anon.get(f"{parts.path}?{parts.query}")


@pytest.fixture
def alice(make_client):
    return make_client("alice")


@pytest.fixture
def anon(make_client):
    return make_client()


def test_no_picture_is_a_null_url(alice):
    assert alice.get("/prof/alice").json() == {"url": None}


def test_an_uploaded_picture_is_served_by_a_signed_link_without_a_token(alice, anon):
    r = put(alice, "alice", JPEG, **{"Content-Type": "application/octet-stream"})
    assert r.status_code == 200, r.text
    url = r.json()["url"]
    assert url == alice.get("/prof/alice").json()["url"]  # the same link all hour
    query = parse_qs(urlsplit(url).query)
    assert set(query) == {"v", "exp", "sig"}
    got = image(anon, url)
    assert got.status_code == 200
    assert got.content == JPEG
    # The type comes from the bytes, never the client's header.
    assert got.headers["content-type"] == "image/jpeg"
    assert got.headers["x-content-type-options"] == "nosniff"
    assert "private" in got.headers["cache-control"]


@pytest.mark.parametrize("data, kind", [
    (JPEG, "image/jpeg"), (PNG, "image/png"), (GIF, "image/gif"), (b"GIF87a" + b"x" * 8, "image/gif"), (WEBP, "image/webp"),
])
def test_the_type_is_read_from_the_magic_bytes(data, kind):
    assert pictures.sniff(data) == kind


@pytest.mark.parametrize("data", [b"", b"hello", b"<svg xmlns='http://www.w3.org/2000/svg'/>", b"RIFF\x00\x00\x00\x00WAVE", b"\xff\xd8"])
def test_anything_but_an_image_is_refused_and_nothing_is_stored(alice, data):
    r = put(alice, "alice", data, **{"Content-Type": "image/jpeg"})
    assert (r.status_code, r.json()) == (415, {"detail": "unsupported-image"})
    assert alice.get("/prof/alice").json() == {"url": None}


def test_a_picture_over_one_mebibyte_is_refused_declared_or_streamed(alice):
    big = JPEG + b"x" * pictures.MAX_PICTURE_BYTES
    r = put(alice, "alice", big)
    assert (r.status_code, r.json()) == (413, {"detail": "picture-too-large"})

    def chunks():  # no Content-Length: the stream itself is capped
        yield JPEG
        for _ in range(17):
            yield b"x" * 65536

    r = alice.put("/prof/alice", content=chunks())
    assert (r.status_code, r.json()) == (413, {"detail": "picture-too-large"})
    assert alice.get("/prof/alice").json() == {"url": None}
    # Exactly at the cap is fine.
    exact = JPEG + b"x" * (pictures.MAX_PICTURE_BYTES - len(JPEG))
    assert put(alice, "alice", exact).status_code == 200


def test_replacing_a_picture_retires_its_old_link(alice, anon):
    old = put(alice, "alice", JPEG).json()["url"]
    new = put(alice, "alice", PNG).json()["url"]
    assert old != new
    assert image(anon, old).status_code == 404
    got = image(anon, new)
    assert (got.status_code, got.content, got.headers["content-type"]) == (200, PNG, "image/png")


def test_delete_answers_like_the_legacy_route_and_retires_the_link(alice, anon):
    url = put(alice, "alice", JPEG).json()["url"]
    assert alice.delete("/prof/alice").json() == {"message": "Profile picture deleted successfully"}
    assert alice.get("/prof/alice").json() == {"url": None}
    assert image(anon, url).status_code == 404
    # Still a 200 when there is nothing to delete (the app counts it as done).
    r = alice.delete("/prof/alice")
    assert (r.status_code, r.json()) == (200, {"message": "No profile picture found"})


def test_pictures_are_the_owners_alone(make_client, alice, anon):
    put(alice, "alice", JPEG)
    bob = make_client("bob")
    for method in ("get", "delete"):
        assert getattr(bob, method)("/prof/alice").status_code == 403
    assert put(bob, "alice", PNG).status_code == 403
    assert anon.get("/prof/alice").status_code == 401
    assert put(anon, "alice", PNG).status_code == 401
    assert anon.delete("/prof/alice").status_code == 401
    # Alice's picture is untouched.
    assert image(anon, alice.get("/prof/alice").json()["url"]).content == JPEG


def test_a_link_must_carry_its_own_valid_unexpired_signature(alice, anon, clock):
    url = put(alice, "alice", JPEG).json()["url"]
    parts = urlsplit(url)
    q = {k: v[0] for k, v in parse_qs(parts.query).items()}

    def fetch(path=parts.path, **change):
        return anon.get(path, params={**q, **change})

    assert fetch().status_code == 200
    assert fetch(sig="0" * 64).json() == {"detail": "picture-link-invalid"}
    assert fetch(sig="é").json() == {"detail": "picture-link-invalid"}  # never a 500
    assert fetch(exp=str(int(q["exp"]) + 3600)).json() == {"detail": "picture-link-invalid"}
    assert fetch(v="0" * 16).json() == {"detail": "picture-link-invalid"}
    # Bob's path with Alice's signature shows nothing of Bob's.
    register(anon, "bob")
    assert fetch(path="/prof/bob/image").json() == {"detail": "picture-link-invalid"}
    assert anon.get(parts.path).status_code == 422
    # Valid for at least an hour, never past the end of the next.
    clock.now += 3600
    assert fetch().status_code == 200
    clock.now += 3600
    assert fetch().json() == {"detail": "picture-link-expired"}
    # A fresh link works again.
    assert image(anon, alice.get("/prof/alice").json()["url"]).status_code == 200


def test_deleting_the_data_or_the_account_removes_the_picture(make_client, anon):
    alice = make_client("alice")
    url = put(alice, "alice", JPEG).json()["url"]
    assert alice.delete("/onboarding/alice").status_code == 200
    assert image(anon, url).status_code == 404

    carol = make_client("carol")
    url = put(carol, "carol", JPEG).json()["url"]
    assert carol.delete("/auth/me").status_code == 200
    # Whoever claims the username next starts without a picture, and the
    # old link never shows theirs.
    heir = make_client(token=register(anon, "carol", email="heir@penny.app"))
    assert heir.get("/prof/carol").json() == {"url": None}
    put(heir, "carol", PNG)
    assert image(anon, url).status_code == 404


@pytest.mark.parametrize("declared", ["9" * 5000, "\u00b2", "12abc", "-5", ""])
def test_a_strange_content_length_is_never_a_500(alice, declared):
    """OC review: Content-Length "²" or 5000 digits made int() raise (500)."""
    r = alice.put("/prof/alice", content=JPEG, headers={"Content-Length": declared.encode("latin-1")})  # raw header bytes
    assert r.status_code in (200, 400, 413, 415), (r.status_code, r.text)
