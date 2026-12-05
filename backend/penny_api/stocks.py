"""B7: market data for the stock page, replacing the legacy
`routers/livestock.py` (`/stocks/live` and `/stocks/historical` on yfinance).

The data still comes from Yahoo Finance: yfinance is a wrapper around
Yahoo's chart API, which this module calls directly (httpx is already a
dependency; yfinance would pull in pandas). The response is what the legacy
`DataFrame.to_dict(orient="index")` produced, which the app parses:
`{"YYYY-MM-DD HH:MM:SS": {"Open", "High", "Low", "Close", "Volume",
"Dividends", "Stock Splits"}}` in chronological order, stamped in the
exchange's local time, prices always JSON floats, an unknown ticker `{}`.

- `live`: yfinance `history(period="1d", interval="1m")`, the latest
  session's minute bars.
- `historical`: yfinance `history(start, end)`: daily bars from `start_date`
  up to but excluding `end_date` (the exchange's calendar dates, stamped at
  midnight), adjusted for splits and dividends (yfinance's `auto_adjust`).

Changed (LEDGER "B7 decisions"): a signed-in token is required; a bad date
is 400 `invalid-date` (a 500 before), a span over ten years is 400
`range-too-long`, and a missing `start_date` means
yesterday as the legacy code intended (it crashed); a bar Yahoo has no
close for is left out (NaN made the legacy JSON response fail); when Yahoo
can't be reached the answer is 502 `market-unavailable` (yfinance printed
the error and returned `{}`). Answers are cached briefly and each account
may ask 60 times a minute. `/stocks/buy` and `/stocks/sell` are not ported:
they never worked (KeyError) and the app trades locally.
"""
import logging
import os
import re
import threading
import time
from collections import OrderedDict, defaultdict, deque
from datetime import date, datetime, timedelta, timezone
from typing import Callable, Deque, Dict, Optional, Tuple
from urllib.parse import quote
from zoneinfo import ZoneInfo

from fastapi import APIRouter, Depends, HTTPException

from .models import UserRow

log = logging.getLogger("uvicorn.error")

CHART_URL = "https://query1.finance.yahoo.com/v8/finance/chart/{ticker}"
UPSTREAM_TIMEOUT_SECONDS = 10
# Yahoo symbols: letters, digits and ^ . = - (e.g. ^NSEI, BRK-B, EURUSD=X).
TICKER = re.compile(r"^[A-Za-z0-9^.=_-]{1,20}$")
RATE_LIMIT = 60
RATE_WINDOW_SECONDS = 60
LIVE_TTL_SECONDS = 60
HISTORICAL_TTL_SECONDS = 15 * 60
CACHE_ENTRIES = 512
# Also bounded by size: a bar is ~1 KB as Python objects, so ~50 MB at most.
CACHE_BARS = 50_000
EARLIEST, LATEST = date(1970, 1, 2), date(2100, 1, 1)
# The app's widest range is 3Y; a span far beyond it would build (and cache) a huge answer.
MAX_SPAN_DAYS = 3660

# (ticker, query params) → (HTTP status, JSON body or {}); raises when Yahoo is unreachable.
Transport = Callable[[str, dict], Tuple[int, dict]]


def yahoo_transport() -> Transport:
    import httpx

    def send(ticker: str, params: dict) -> Tuple[int, dict]:
        r = httpx.get(
            CHART_URL.format(ticker=quote(ticker, safe="")), params=params,
            headers={"User-Agent": "Mozilla/5.0 (compatible; penny-api)"}, timeout=UPSTREAM_TIMEOUT_SECONDS,
        )
        try:
            return r.status_code, r.json()
        except ValueError:
            return r.status_code, {}
    return send


def transport_from_env() -> Optional[Transport]:
    """`PENNY_MARKET_DATA=off` turns market data off (503)."""
    return None if os.getenv("PENNY_MARKET_DATA", "").strip().lower() == "off" else yahoo_transport()


class MarketUnavailable(Exception):
    pass


def _float(value) -> Optional[float]:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    f = float(value)
    return f if f == f and f not in (float("inf"), float("-inf")) else None


def _chart(status: int, body: dict) -> Optional[dict]:
    """The chart result, None for "no such data" (an unknown ticker, a range
    Yahoo refuses: yfinance's empty frame), MarketUnavailable otherwise."""
    chart = body.get("chart") if isinstance(body, dict) else None
    error = chart.get("error") if isinstance(chart, dict) else None
    if status in (400, 404, 422) and error:
        return None
    if status != 200 or not isinstance(chart, dict):
        raise MarketUnavailable(f"status {status}")
    results = chart.get("result")
    if not results:
        return None
    if not isinstance(results, list) or not isinstance(results[0], dict):
        raise MarketUnavailable("malformed result")
    return results[0]


def bars(result: Optional[dict], daily: bool, start: Optional[date] = None,
         end: Optional[date] = None) -> Dict[str, dict]:
    """Yahoo's chart → the legacy `to_dict(orient="index")` shape."""
    if result is None:
        return {}
    try:
        zone = ZoneInfo(result["meta"]["exchangeTimezoneName"])
        stamps = result.get("timestamp") or []
        quote_ = result["indicators"]["quote"][0]
        adjclose = (result["indicators"].get("adjclose") or [{}])[0].get("adjclose") if daily else None
    except (KeyError, IndexError, TypeError, ValueError) as e:
        raise MarketUnavailable(f"malformed chart: {type(e).__name__}")
    events = result.get("events") or {}
    dividends, splits = {}, {}
    for e in (events.get("dividends") or {}).values():
        if isinstance(e, dict) and _float(e.get("date")) is not None and _float(e.get("amount")) is not None:
            dividends[datetime.fromtimestamp(e["date"], zone).date()] = float(e["amount"])
    for e in (events.get("splits") or {}).values():
        num, den = _float((e or {}).get("numerator")), _float((e or {}).get("denominator"))
        if num and den and _float(e.get("date")) is not None:
            splits[datetime.fromtimestamp(e["date"], zone).date()] = num / den

    def column(name):
        values = quote_.get(name) or []
        return lambda i: _float(values[i]) if i < len(values) else None

    open_, high, low, close, volume = (column(n) for n in ("open", "high", "low", "close", "volume"))
    out: Dict[str, dict] = {}
    for i, ts in enumerate(stamps):
        c = close(i)
        if _float(ts) is None or c is None:
            continue  # no trade that minute/day: yfinance drops the row
        local = datetime.fromtimestamp(ts, zone)
        day = local.date()
        if daily:
            if (start and day < start) or (end and day >= end):
                continue
            local = datetime(day.year, day.month, day.day)
        factor = 1.0
        if adjclose is not None:
            adjusted = _float(adjclose[i]) if i < len(adjclose) else None
            if adjusted is not None and c:
                factor = adjusted / c
        price = lambda v: (v * factor) if v is not None else c * factor  # noqa: E731
        out[local.strftime("%Y-%m-%d %H:%M:%S")] = {
            "Open": price(open_(i)), "High": price(high(i)), "Low": price(low(i)), "Close": c * factor,
            "Volume": int(volume(i) or 0),
            "Dividends": dividends.get(day, 0.0) if daily else 0.0,
            "Stock Splits": splits.get(day, 0.0) if daily else 0.0,
        }
    return out


def _day(text: str) -> date:
    try:
        if not text.isascii():  # strptime's \d takes "２０２６" too
            raise ValueError(text)
        day = datetime.strptime(text, "%Y-%m-%d").date()
    except (ValueError, TypeError):
        raise HTTPException(400, "invalid-date")
    if not EARLIEST <= day <= LATEST:
        raise HTTPException(400, "invalid-date")
    return day


def _epoch(day: date) -> int:
    return int(datetime(day.year, day.month, day.day, tzinfo=timezone.utc).timestamp())


def build_router(me_dependency, transport: Optional[Transport],
                 clock: Callable[[], float] = time.time) -> APIRouter:
    router = APIRouter()
    recent: Dict[str, Deque[float]] = defaultdict(deque)
    cache: "OrderedDict[tuple, Tuple[float, dict]]" = OrderedDict()
    held = [0]  # bars in the cache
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

    def answer(user: UserRow, key: tuple, ttl: int, fetch: Callable[[], dict]) -> dict:
        if transport is None:
            raise HTTPException(503, "market-unavailable")
        if not within_rate(user.uid):
            raise HTTPException(429, "market-rate-limited")
        now = clock()
        with lock:
            hit = cache.get(key)
            if hit and now - hit[0] < ttl:
                return hit[1]
        try:
            data = fetch()
        except MarketUnavailable as e:
            log.warning("market data unavailable for %s: %s", key[1], e)
            raise HTTPException(502, "market-unavailable")
        except Exception as e:  # timeout, DNS, TLS…: Yahoo is unreachable
            log.warning("market data unreachable for %s: %s", key[1], type(e).__name__)
            raise HTTPException(502, "market-unavailable")
        with lock:
            old = cache.pop(key, None)
            if old:
                held[0] -= len(old[1])
            cache[key] = (now, data)
            held[0] += len(data)
            while cache and (len(cache) > CACHE_ENTRIES or held[0] > CACHE_BARS):
                _, (_, dropped) = cache.popitem(last=False)
                held[0] -= len(dropped)
        return data

    @router.get("/stocks/live")
    def live(ticker: str, user: UserRow = Depends(me_dependency)):
        if not TICKER.match(ticker):
            return {}  # yfinance's empty frame for a symbol that can't exist
        return answer(user, ("live", ticker), LIVE_TTL_SECONDS,
                      lambda: bars(_chart(*transport(ticker, {"interval": "1m", "range": "1d"})), daily=False))

    @router.get("/stocks/historical")
    def historical(ticker: str, start_date: Optional[str] = None, end_date: Optional[str] = None,
                   user: UserRow = Depends(me_dependency)):
        today = datetime.fromtimestamp(clock(), timezone.utc).date()
        if start_date is None:
            start, end = today - timedelta(days=1), today + timedelta(days=1)  # through now
        else:
            start = _day(start_date)
            end = _day(end_date) if end_date is not None else today
        if (end - start).days > MAX_SPAN_DAYS:
            raise HTTPException(400, "range-too-long")
        if not TICKER.match(ticker) or start >= end:
            return {}
        # The exchange's calendar dates: ask a day either side in UTC, keep [start, end) locally.
        params = {"interval": "1d", "events": "div,splits",
                  "period1": _epoch(start - timedelta(days=1)), "period2": _epoch(end + timedelta(days=1))}
        return answer(user, ("historical", ticker, start, end), HISTORICAL_TTL_SECONDS,
                      lambda: bars(_chart(*transport(ticker, params)), daily=True, start=start, end=end))

    return router
