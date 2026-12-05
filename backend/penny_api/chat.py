"""B4: Penny AI on the server, backed by Google Gemini.

Replaces the legacy `routers/chatbot.py` (gemini-1.5-pro, retired; a FAISS
index over a PDF; history kept per process) and the Flutter app's bundled
key. The key now lives only on the server (`GEMINI_API_KEY`); the app sends
its month snapshot (`AiContext`: the numbers it already shows) and the
thread's recent turns, and gets back reply text plus, at most, one
confirm-before-acting proposal.

Proposals are policed here, not trusted to the model: the only destination
is the Emergency Fund goal (the one allocation the app records from chat),
the amount must be a positive whole number of rupees no larger than the
month's unallocated cash, and nothing moves until the user taps Confirm in
the app (which records it through /allocations).
"""
import json
import logging
import math
import os
import threading
import time
from collections import defaultdict, deque
from decimal import ROUND_HALF_UP, Decimal, localcontext
from typing import Annotated, Callable, Deque, Dict, List, Literal, Optional, Tuple

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field

from .models import UserRow

log = logging.getLogger("uvicorn.error")

DEFAULT_MODEL = "gemini-3.5-flash-lite"
GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
EMERGENCY_FUND = "Emergency Fund goal"
# Per account: a runaway client can't burn the (free-tier) key's quota.
RATE_LIMIT = 20
RATE_WINDOW_SECONDS = 60
UPSTREAM_TIMEOUT_SECONDS = 40
BLOCKED_REPLY = "I can't help with that one. Ask me about your budget, spending or SIP."

Money = Annotated[float, Field(allow_inf_nan=False)]
Short = Annotated[str, Field(max_length=60)]


class Bucket(BaseModel):
    actual: Money
    target: Money
    remainder: Money


class Snapshot(BaseModel):
    """The app's AiContext: the month as the user's screens show it."""
    monthLabel: Short
    txCount: Annotated[int, Field(ge=0, le=100_000)]
    income: Money
    spent: Money
    retained: Money
    needs: Bucket
    wants: Bucket
    sipRecorded: Money
    sipGoal: Money
    goalAllocated: Money
    unallocated: Money
    foodSpend: Money
    cardDiningCount: Annotated[int, Field(ge=0, le=100_000)]
    cardDiningAvg: Money


class Turn(BaseModel):
    role: Literal["user", "model"]
    text: Annotated[str, Field(min_length=1, max_length=4000)]


class ChatRequest(BaseModel):
    question: Annotated[str, Field(min_length=1, max_length=2000)]
    context: Snapshot
    history: Annotated[List[Turn], Field(max_length=20)] = []


# (status, decoded JSON body); raises on transport failure or timeout.
Transport = Callable[[str, dict], Tuple[int, dict]]


def gemini_transport(api_key: str) -> Transport:
    import httpx

    def send(model: str, body: dict) -> Tuple[int, dict]:
        r = httpx.post(
            GEMINI_URL.format(model=model), json=body,
            headers={"x-goog-api-key": api_key}, timeout=UPSTREAM_TIMEOUT_SECONDS,
        )
        try:
            return r.status_code, r.json()
        except ValueError:
            return r.status_code, {}
    return send


def _inr(amount: float) -> str:
    """₹ with en-IN grouping (12,34,567): exactly the app's Inr.plain — the
    exact binary value rounded half-up to paise; whole rupees print without
    decimals, anything else with two ("₹1,975.50")."""
    with localcontext() as ctx:
        ctx.prec = 400  # a finite double has at most 309 integer digits (BigDecimal is unbounded)
        scaled = Decimal(amount).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
        sign = "−" if scaled < 0 else ""
        whole, _, paise = f"{abs(scaled):.2f}".partition(".")
    head, tail = whole[:-3], whole[-3:]
    groups = []
    while len(head) > 2:
        groups.insert(0, head[-2:])
        head = head[:-2]
    if head:
        groups.insert(0, head)
    fraction = "" if paise == "00" else f".{paise}"
    return f"{sign}₹{','.join(groups + [tail])}{fraction}"


def system_prompt(c: Snapshot) -> str:
    return f"""You are Penny AI, the assistant inside Penny, a personal-finance app for users in India.
Answer the user's question using ONLY the month snapshot below; never invent numbers.
Write money in Indian rupees like ₹12,34,567, copying figures as the snapshot shows them. Be concise: at most 120 words,
plain sentences; when listing, start each item on its own line with "• ". No markdown headings, bold or tables.
You give general, informational guidance, not personalized investment advice; say so
briefly when you discuss investing, and never promise returns.
You cannot move money. You may PROPOSE one allocation, and only when the user asks to move,
set aside or save money into their emergency fund: put the amount in "proposal". The amount
must be a positive whole number of rupees and at most the unallocated cash. Otherwise
"proposal" is null. The app asks the user to confirm before recording anything.

Month snapshot ({c.monthLabel}, {c.txCount} transactions):
- Income {_inr(c.income)}; spent {_inr(c.spent)}; retained after spending {_inr(c.retained)}
- 50/30/20 plan: Needs {_inr(c.needs.actual)} of {_inr(c.needs.target)} target ({_inr(c.needs.remainder)} remaining);
  Wants {_inr(c.wants.actual)} of {_inr(c.wants.target)} target ({_inr(c.wants.remainder)} remaining)
- SIP recorded {_inr(c.sipRecorded)} of a {_inr(c.sipGoal)} goal (20% of income)
- Other goal allocations {_inr(c.goalAllocated)}; unallocated cash {_inr(c.unallocated)}
- Food & Dining spend {_inr(c.foodSpend)}; {c.cardDiningCount} card dining transactions averaging {_inr(c.cardDiningAvg)}
"""


RESPONSE_SCHEMA = {
    "type": "OBJECT",
    "properties": {
        "reply": {"type": "STRING"},
        "proposal": {
            "type": "OBJECT", "nullable": True,
            "properties": {"amount": {"type": "NUMBER"}}, "required": ["amount"],
        },
    },
    "required": ["reply"],
}


def gemini_body(req: ChatRequest) -> dict:
    contents = [{"role": t.role, "parts": [{"text": t.text}]} for t in req.history]
    contents.append({"role": "user", "parts": [{"text": req.question}]})
    return {
        "systemInstruction": {"parts": [{"text": system_prompt(req.context)}]},
        "contents": contents,
        "generationConfig": {
            "temperature": 0.4,
            "maxOutputTokens": 1024,
            "responseMimeType": "application/json",
            "responseSchema": RESPONSE_SCHEMA,
        },
    }


def police_proposal(raw, unallocated: float) -> Optional[dict]:
    """The model's proposal, if it is one the app may offer."""
    if not isinstance(raw, dict):
        return None
    amount = raw.get("amount")
    if isinstance(amount, bool) or not isinstance(amount, (int, float)) or not math.isfinite(amount):
        return None
    amount = float(round(amount))
    if amount <= 0 or amount > math.floor(unallocated):
        return None
    return {"amount": amount, "toLabel": EMERGENCY_FUND}


def read_reply(status: int, body: dict, unallocated: float) -> dict:
    """Gemini's answer as the app's {parts, proposal}; raises HTTPException."""
    if status == 429:
        raise HTTPException(503, "chat-busy")
    if status != 200:
        log.warning("Gemini answered %s: %s", status, str(body.get("error", ""))[:300])
        raise HTTPException(502, "chat-failed")
    candidates = body.get("candidates") or []
    if not candidates:
        # A blocked prompt comes back with promptFeedback and no candidates.
        return {"parts": [BLOCKED_REPLY], "proposal": None}
    candidate = candidates[0]
    text = "".join(
        p.get("text", "") for p in (candidate.get("content") or {}).get("parts", [])
        if isinstance(p, dict) and not p.get("thought")
    ).strip()
    if candidate.get("finishReason") == "SAFETY" or not text:
        if candidate.get("finishReason") == "SAFETY":
            return {"parts": [BLOCKED_REPLY], "proposal": None}
        raise HTTPException(502, "chat-failed")
    try:
        parsed = json.loads(text)
    except ValueError:
        parsed = None
    if isinstance(parsed, dict) and "reply" in parsed:
        # The JSON we asked for is authoritative: a blank reply is a failure,
        # not text to show.
        if not isinstance(parsed["reply"], str) or not parsed["reply"].strip():
            raise HTTPException(502, "chat-failed")
        return {"parts": [parsed["reply"].strip()],
                "proposal": police_proposal(parsed.get("proposal"), unallocated)}
    if candidate.get("finishReason") == "MAX_TOKENS":
        raise HTTPException(502, "chat-failed")  # truncated JSON: not worth showing
    # Not the JSON we asked for: show the text, never act on it.
    return {"parts": [text], "proposal": None}


def build_router(me_dependency, transport: Optional[Transport], model: str,
                 clock: Callable[[], float] = time.time) -> APIRouter:
    router = APIRouter()
    recent: Dict[str, Deque[float]] = defaultdict(deque)
    lock = threading.Lock()

    def within_rate(uid: str) -> bool:
        now = clock()
        with lock:
            calls = recent[uid]
            while calls and now - calls[0] >= RATE_WINDOW_SECONDS:
                calls.popleft()
            if len(calls) >= RATE_LIMIT:
                return False
            calls.append(now)
            return True

    @router.post("/chat")
    def chat(req: ChatRequest, user: UserRow = Depends(me_dependency)):
        if transport is None:
            raise HTTPException(503, "chat-unavailable")
        if not within_rate(user.uid):
            raise HTTPException(429, "chat-rate-limited")
        try:
            status, body = transport(model, gemini_body(req))
        except Exception as e:  # timeout, DNS, TLS…: the provider is unreachable
            log.warning("Gemini unreachable: %s", type(e).__name__)
            raise HTTPException(502, "chat-failed")
        return read_reply(status, body, req.context.unallocated)

    return router


def transport_from_env() -> Tuple[Optional[Transport], str]:
    key = os.getenv("GEMINI_API_KEY", "").strip()
    model = os.getenv("PENNY_GEMINI_MODEL", "").strip() or DEFAULT_MODEL
    return (gemini_transport(key) if key else None), model
