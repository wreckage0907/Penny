"""B5: profile pictures, replacing the legacy `/prof` routes on Firebase
Storage (backend/routers/profile.py).

Kept from the legacy contract: `GET /prof/{username}` answers `{"url": …}`
(null when there is no picture) with a link that expires, as Storage's
1-hour signed URLs did; `DELETE /prof/{username}` answers 200 with
"Profile picture deleted successfully" or "No profile picture found".

Changed (LEDGER "B5 decisions"): every route is the caller's own username
(the legacy routes took anyone's); `PUT` takes the image itself as the
request body (the app downscales it first) instead of a multipart form,
the type is read from the bytes, and the size is capped; the legacy
`POST /prof` (onboarding upload) is not ported, as the native app never
calls it. The link points at `GET /prof/{username}/image`, which needs no
token (the image loader can't send one) but a signature that expires.
"""
import hashlib
import hmac
import secrets
from typing import Callable, Optional

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from sqlalchemy.orm import Session

from .models import ProfilePictureRow
from .user_state import _insert

MAX_PICTURE_BYTES = 1024 * 1024
# Links stay valid until the end of the next hour: an hour or more, and the
# same link all hour, so the image loader's cache keeps working.
LINK_WINDOW_SECONDS = 3600

PICTURE_DELETED = "Profile picture deleted successfully"
NO_PICTURE = "No profile picture found"


def sniff(data: bytes) -> Optional[str]:
    """The image type from its magic bytes (the legacy routes allowed
    png/jpg/jpeg/gif; WebP is what Android's photo picker often returns)."""
    if data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if data[:6] in (b"GIF87a", b"GIF89a"):
        return "image/gif"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return None


async def picture_body(request: Request) -> bytes:
    """The request body, refused past [MAX_PICTURE_BYTES] without reading it all."""
    declared = request.headers.get("content-length", "")
    # ASCII digits only ("²".isdigit() is true, and int() refuses it and
    # absurdly long strings); anything else falls to the streamed cap.
    if declared.isascii() and declared.isdigit() and (len(declared) > 18 or int(declared) > MAX_PICTURE_BYTES):
        raise HTTPException(413, "picture-too-large")
    chunks, size = [], 0
    async for chunk in request.stream():
        size += len(chunk)
        if size > MAX_PICTURE_BYTES:
            raise HTTPException(413, "picture-too-large")
        chunks.append(chunk)
    return b"".join(chunks)


def build_router(session_dependency, owner_dependency, secret: str,
                 clock: Callable[[], float]) -> APIRouter:
    router = APIRouter()
    db_dep = Depends(session_dependency)
    owner = Depends(owner_dependency)
    key = hashlib.sha256(b"penny-profile-picture:" + secret.encode()).digest()

    def signature(user_id: str, version: str, expires: int) -> str:
        message = f"{user_id}\n{version}\n{expires}".encode()
        return hmac.new(key, message, hashlib.sha256).hexdigest()

    def link(request: Request, row: Optional[ProfilePictureRow]) -> Optional[str]:
        if row is None:
            return None
        expires = (int(clock()) // LINK_WINDOW_SECONDS + 2) * LINK_WINDOW_SECONDS
        url = request.url_for("profile_picture_image", user_id=row.user_id)
        return str(url.include_query_params(
            v=row.version, exp=expires, sig=signature(row.user_id, row.version, expires),
        ))

    @router.get("/prof/{user_id}", dependencies=[owner])
    def picture_url(user_id: str, request: Request, db: Session = db_dep):
        return {"url": link(request, db.get(ProfilePictureRow, user_id))}

    @router.put("/prof/{user_id}", dependencies=[owner])
    def put_picture(user_id: str, request: Request, data: bytes = Depends(picture_body),
                    db: Session = db_dep):
        content_type = sniff(data)
        if content_type is None:
            raise HTTPException(415, "unsupported-image")
        # One atomic upsert: concurrent uploads never collide into a 500;
        # the last one wins.
        values = {"content_type": content_type, "data": data, "version": secrets.token_hex(8)}
        insert = _insert(db)(ProfilePictureRow).values(user_id=user_id, **values)
        db.execute(insert.on_conflict_do_update(
            index_elements=["user_id"], set_={k: insert.excluded[k] for k in values},
        ))
        db.commit()
        return {"url": link(request, ProfilePictureRow(user_id=user_id, **values))}

    @router.delete("/prof/{user_id}", dependencies=[owner])
    def delete_picture(user_id: str, db: Session = db_dep):
        row = db.get(ProfilePictureRow, user_id)
        if row is None:
            return {"message": NO_PICTURE}
        db.delete(row)
        db.commit()
        return {"message": PICTURE_DELETED}

    @router.get("/prof/{user_id}/image", name="profile_picture_image")
    def picture_image(user_id: str, v: str, exp: int, sig: str, db: Session = db_dep):
        if not hmac.compare_digest(sig.encode(), signature(user_id, v, exp).encode()):
            raise HTTPException(403, "picture-link-invalid")
        if exp <= clock():
            raise HTTPException(403, "picture-link-expired")
        row = db.get(ProfilePictureRow, user_id)
        if row is None or not hmac.compare_digest(row.version.encode(), v.encode()):
            raise HTTPException(404, "picture-not-found")  # replaced or removed since
        return Response(row.data, media_type=row.content_type, headers={
            "Cache-Control": "private, max-age=3600",
            "X-Content-Type-Options": "nosniff",
        })

    return router
