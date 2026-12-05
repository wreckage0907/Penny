"""Password hashing and JWTs for the Penny API (maintainer decision: JWT).

Tokens are HS256 JWTs: {"sub": uid, "ver": token_version, "iat", "exp"}.
They are checked against the user's current `token_version` on every
request, so a password change/reset or account deletion revokes every
token issued before it. Plain sign-out is client-side (forget the token).

Passwords are hashed with scrypt (stdlib), a fresh salt per hash.
"""
import base64
import hashlib
import hmac
import secrets
from dataclasses import dataclass
from typing import Callable, Optional

import jwt

TOKEN_TTL_SECONDS = 30 * 24 * 3600
_SCRYPT = {"n": 2**14, "r": 8, "p": 1}


def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    digest = hashlib.scrypt(password.encode(), salt=salt, dklen=32, **_SCRYPT)
    return "scrypt${}${}".format(
        base64.b64encode(salt).decode(), base64.b64encode(digest).decode()
    )


def verify_password(password: str, stored: str) -> bool:
    try:
        scheme, salt_b64, digest_b64 = stored.split("$")
    except ValueError:
        return False
    if scheme != "scrypt":
        return False
    expected = base64.b64decode(digest_b64)
    actual = hashlib.scrypt(
        password.encode(), salt=base64.b64decode(salt_b64), dklen=len(expected), **_SCRYPT
    )
    return hmac.compare_digest(actual, expected)


def hash_code(uid: str, code: str) -> str:
    """Reset codes are short-lived; a keyed digest keeps them out of the DB."""
    return hashlib.sha256(f"{uid}:{code}".encode()).hexdigest()


@dataclass(frozen=True)
class TokenClaims:
    uid: str
    version: int


class Tokens:
    def __init__(self, secret: str, clock: Callable[[], float]):
        if len(secret) < 32:
            raise ValueError("PENNY_JWT_SECRET must be at least 32 characters")
        self._secret = secret
        self._clock = clock

    def issue(self, uid: str, version: int) -> str:
        now = int(self._clock())
        payload = {"sub": uid, "ver": version, "iat": now, "exp": now + TOKEN_TTL_SECONDS}
        return jwt.encode(payload, self._secret, algorithm="HS256")

    def read(self, token: str) -> Optional[TokenClaims]:
        try:
            payload = jwt.decode(
                token, self._secret, algorithms=["HS256"],
                options={"require": ["sub", "ver", "exp"], "verify_exp": False, "verify_iat": False, "verify_nbf": False},
            )
        except jwt.PyJWTError:
            return None
        # Time checks use the injectable clock (PyJWT would use the wall clock).
        if not isinstance(payload.get("exp"), int) or payload["exp"] <= self._clock():
            return None
        if not isinstance(payload.get("sub"), str) or not isinstance(payload.get("ver"), int):
            return None
        return TokenClaims(payload["sub"], payload["ver"])
