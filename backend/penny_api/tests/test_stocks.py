"""B7: market data on /stocks (backend/penny_api/stocks.py), against a scripted Yahoo."""
import json
from contextlib import ExitStack
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo

import pytest
from fastapi.testclient import TestClient

from penny_api import stocks
from penny_api.main import create_app

from .conftest import SECRET, register

NY = ZoneInfo("America/New_York")


def ts(text, zone=NY):
    return int(datetime.strptime(text, "%Y-%m-%d %H:%M").replace(tzinfo=zone).timestamp())


def chart(stamps, closes, zone="America/New_York", opens=None, adjclose=None, events=None, volumes=None):
    quote = {
        "open": opens if opens is not None else closes, "high": closes, "low": closes, "close": closes,
        "volume": volumes if volumes is not None else [1000] * len(closes),
    }
    result = {"meta": {"exchangeTimezoneName": zone}, "timestamp": stamps, "indicators": {"quote": [quote]}}
    if adjclose is not None:
        result["indicators"]["adjclose"] = [{"adjclose": adjclose}]
    if events:
        result["events"] = events
    return 200, {"chart": {"result": [result], "error": None}}


NOT_FOUND = (404, {"chart": {"result": None, "error": {"code": "Not Found", "description": "No data found, symbol may be delisted"}}})


class Yahoo:
    """A scripted chart API: records each call, answers from `reply`."""

    def __init__(self):
        self.calls = []
        self.reply = lambda ticker, params: NOT_FOUND

    def __call__(self, ticker, params):
        self.calls.append((ticker, dict(params)))
        r = self.reply(ticker, params)
        if isinstance(r, Exception):
            raise r
        return r


@pytest.fixture
def yahoo():
    return Yahoo()


@pytest.fixture
def market(engine, clock, yahoo):
    """make(username) → a client of an app whose market is `yahoo`."""
    app = create_app(engine, SECRET, clock, lambda *_: None, market_transport=yahoo)
    with ExitStack() as stack:
        def make(username=""):
            c = stack.enter_context(TestClient(app))  # runs startup: the tables
            if username:
                c.headers["Authorization"] = f"Bearer {register(c, username)}"
            return c
        yield make


def test_every_route_needs_a_signed_in_token(market, yahoo):
    anon = market()
    assert anon.get("/stocks/live", params={"ticker": "AAPL"}).status_code == 401
    assert anon.get("/stocks/historical", params={"ticker": "AAPL", "start_date": "2026-11-01", "end_date": "2026-12-01"}).status_code == 401
    assert yahoo.calls == []


def test_live_is_the_sessions_minute_bars_in_the_legacy_shape(market, yahoo):
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30"), ts("2026-12-04 09:31"), ts("2026-12-04 09:32")],
                                     [348.364990234375, 350, None], opens=[348.0, 349.5, None], volumes=[1200, 900, None])
    r = market("ana").get("/stocks/live", params={"ticker": "AAPL"})
    assert r.status_code == 200
    assert yahoo.calls == [("AAPL", {"interval": "1m", "range": "1d"})]
    # Exchange-local stamps, in order; a minute without a close is left out.
    assert list(r.json()) == ["2026-12-04 09:30:00", "2026-12-04 09:31:00"]
    assert r.json()["2026-12-04 09:30:00"] == {
        "Open": 348.0, "High": 348.364990234375, "Low": 348.364990234375, "Close": 348.364990234375,
        "Volume": 1200, "Dividends": 0.0, "Stock Splits": 0.0,
    }
    # Prices are JSON floats even when Yahoo sends a whole number: the app
    # refuses an int Close (StockLogic.points keeps the old chart).
    assert '"Close":350.0' in r.text.replace(" ", "")


def test_historical_is_daily_bars_from_start_up_to_but_not_including_end(market, yahoo):
    # ^NSEI: the exchange's own calendar (IST); Yahoo stamps daily bars at the open.
    ist = ZoneInfo("Asia/Kolkata")
    days = ["2026-11-27", "2026-11-30", "2026-12-01", "2026-12-02"]
    yahoo.reply = lambda t, p: chart([ts(f"{d} 09:15", ist) for d in days], [26175.75, 26032.19921875, 25986.0, 26010.5],
                                     zone="Asia/Kolkata")
    r = market("ana").get("/stocks/historical", params={"ticker": "^NSEI", "start_date": "2026-11-30", "end_date": "2026-12-02"})
    assert r.status_code == 200
    assert list(r.json()) == ["2026-11-30 00:00:00", "2026-12-01 00:00:00"]
    assert r.json()["2026-12-01 00:00:00"]["Close"] == 25986.0
    ticker, params = yahoo.calls[0]
    assert ticker == "^NSEI"
    assert params["interval"] == "1d" and params["events"] == "div,splits"
    # A day of slack either side, so no exchange's calendar day is cut off.
    assert params["period1"] < ts("2026-11-30 00:00", ist) and params["period2"] > ts("2026-12-02 00:00", ist)


def test_historical_prices_are_adjusted_and_carry_dividends_and_splits(market, yahoo):
    d1, d2 = ts("2026-11-30 09:30"), ts("2026-12-01 09:30")
    yahoo.reply = lambda t, p: chart(
        [d1, d2], [200.0, 100.0], opens=[198.0, 101.0], adjclose=[99.0, 100.0],
        events={"dividends": {str(d1): {"amount": 0.25, "date": d1}},
                "splits": {str(d2): {"numerator": 2, "denominator": 1, "date": d2}}},
    )
    body = market("ana").get("/stocks/historical", params={"ticker": "AAPL", "start_date": "2026-11-30", "end_date": "2026-12-02"}).json()
    first, second = body["2026-11-30 00:00:00"], body["2026-12-01 00:00:00"]
    # yfinance auto_adjust: Close = adjusted close, the rest scaled alike.
    assert first["Close"] == 99.0 and first["Open"] == pytest.approx(198.0 * 99.0 / 200.0)
    assert (first["Dividends"], first["Stock Splits"]) == (0.25, 0.0)
    assert (second["Close"], second["Dividends"], second["Stock Splits"]) == (100.0, 0.0, 2.0)


@pytest.mark.parametrize("reply", [
    NOT_FOUND,
    (400, {"chart": {"result": None, "error": {"code": "Bad Request", "description": "Invalid input"}}}),
    (200, {"chart": {"result": [], "error": None}}),
])
def test_an_unknown_ticker_or_a_refused_range_is_an_empty_object(market, yahoo, reply):
    yahoo.reply = lambda t, p: reply
    c = market("ana")
    assert c.get("/stocks/live", params={"ticker": "NOPE"}).json() == {}
    assert c.get("/stocks/historical", params={"ticker": "NOPE", "start_date": "2026-11-01", "end_date": "2026-12-01"}).json() == {}


@pytest.mark.parametrize("ticker", ["", "a b", "../x", "A" * 21, "AAPL/../MSFT", "é"])
def test_a_symbol_that_cant_exist_is_empty_without_asking_yahoo(market, yahoo, ticker):
    c = market("ana")
    assert c.get("/stocks/live", params={"ticker": ticker}).json() == {}
    assert c.get("/stocks/historical", params={"ticker": ticker, "start_date": "2026-11-01", "end_date": "2026-12-01"}).json() == {}
    assert yahoo.calls == []


@pytest.mark.parametrize("start, end", [
    ("2026-13-01", "2026-12-01"), ("yesterday", "2026-12-01"), ("2026-11-01", "1/12/2026"),
    ("1969-12-31", "2026-12-01"), ("2026-11-01", "9999-01-01"), ("２０２６-11-01", "2026-12-01"),
])
def test_a_bad_date_is_400_never_a_500(market, yahoo, start, end):
    r = market("ana").get("/stocks/historical", params={"ticker": "AAPL", "start_date": start, "end_date": end})
    assert (r.status_code, r.json()) == (400, {"detail": "invalid-date"})
    assert yahoo.calls == []


def test_dates_default_like_the_legacy_route_and_an_empty_range_asks_nothing(market, yahoo, clock):
    clock.now = datetime(2026, 12, 4, 15, 0, tzinfo=ZoneInfo("UTC")).timestamp()
    yahoo.reply = lambda t, p: chart([ts("2026-12-03 09:30"), ts("2026-12-04 09:30")], [10.0, 11.0])
    c = market("ana")
    # No start_date: yesterday through now (the legacy code meant this, and crashed).
    assert list(c.get("/stocks/historical", params={"ticker": "AAPL"}).json()) == ["2026-12-03 00:00:00", "2026-12-04 00:00:00"]
    # No end_date: up to today, exclusive.
    assert list(c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": "2026-12-03"}).json()) == ["2026-12-03 00:00:00"]
    calls = len(yahoo.calls)
    assert c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": "2026-12-04", "end_date": "2026-12-04"}).json() == {}
    assert c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": "2026-12-05", "end_date": "2026-12-04"}).json() == {}
    assert len(yahoo.calls) == calls


@pytest.mark.parametrize("reply", [
    ConnectionError("dns"), TimeoutError(),
    (429, {}), (500, {"chart": {"result": None, "error": {"code": "Internal"}}}), (200, {}), (200, {"chart": {"result": [7]}}),
    (200, {"chart": {"result": [{"meta": {}, "timestamp": [1], "indicators": {"quote": [{}]}}]}}),
    (200, {"chart": {"result": [{"meta": {"exchangeTimezoneName": "Mars/Olympus"}, "indicators": {"quote": [{}]}}]}}),
])
def test_when_yahoo_cant_be_had_the_answer_is_502_and_nothing_is_cached(market, yahoo, reply):
    yahoo.reply = lambda t, p: reply
    c = market("ana")
    r = c.get("/stocks/live", params={"ticker": "AAPL"})
    assert (r.status_code, r.json()) == (502, {"detail": "market-unavailable"})
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30")], [1.5])
    assert c.get("/stocks/live", params={"ticker": "AAPL"}).json()["2026-12-04 09:30:00"]["Close"] == 1.5


def test_odd_values_from_yahoo_never_make_a_500(market, yahoo):
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30"), "x", ts("2026-12-04 09:32"), ts("2026-12-04 09:33")],
                                     [1.0, 2.0, "3", float("nan")], opens=[None], volumes=[True])
    r = market("ana").get("/stocks/live", params={"ticker": "AAPL"})
    assert r.status_code == 200
    assert r.json() == {"2026-12-04 09:30:00": {"Open": 1.0, "High": 1.0, "Low": 1.0, "Close": 1.0,
                                                "Volume": 0, "Dividends": 0.0, "Stock Splits": 0.0}}


def test_answers_are_cached_briefly_per_ticker_and_range(market, yahoo, clock):
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30")], [1.0])
    ana, bob = market("ana"), market("bob")
    for c in (ana, bob, ana):
        c.get("/stocks/live", params={"ticker": "AAPL"})
    assert len(yahoo.calls) == 1  # shared: market data is the same for everyone
    ana.get("/stocks/live", params={"ticker": "TSLA"})
    assert len(yahoo.calls) == 2
    clock.now += stocks.LIVE_TTL_SECONDS
    ana.get("/stocks/live", params={"ticker": "AAPL"})
    assert len(yahoo.calls) == 3

    week = {"ticker": "AAPL", "start_date": "2026-11-27", "end_date": "2026-12-04"}
    ana.get("/stocks/historical", params=week)
    ana.get("/stocks/historical", params=week)
    ana.get("/stocks/historical", params={**week, "start_date": "2026-11-04"})
    assert len(yahoo.calls) == 5
    clock.now += stocks.HISTORICAL_TTL_SECONDS
    ana.get("/stocks/historical", params=week)
    assert len(yahoo.calls) == 6


def test_each_account_may_ask_sixty_times_a_minute(market, yahoo, clock):
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30")], [1.0])
    ana, bob = market("ana"), market("bob")
    for _ in range(stocks.RATE_LIMIT):
        assert ana.get("/stocks/live", params={"ticker": "AAPL"}).status_code == 200
    r = ana.get("/stocks/live", params={"ticker": "AAPL"})
    assert (r.status_code, r.json()) == (429, {"detail": "market-rate-limited"})
    assert bob.get("/stocks/live", params={"ticker": "AAPL"}).status_code == 200
    clock.now += stocks.RATE_WINDOW_SECONDS
    assert ana.get("/stocks/live", params={"ticker": "AAPL"}).status_code == 200


def test_market_data_can_be_turned_off(engine, clock, monkeypatch):
    monkeypatch.setenv("PENNY_MARKET_DATA", "off")
    assert stocks.transport_from_env() is None
    app = create_app(engine, SECRET, clock, lambda *_: None)
    with TestClient(app) as c:
        c.headers["Authorization"] = f"Bearer {register(c, 'erin')}"
        r = c.get("/stocks/live", params={"ticker": "AAPL"})
        assert (r.status_code, r.json()) == (503, {"detail": "market-unavailable"})


def test_the_suite_never_reaches_yahoo(client):
    """conftest's app has the network off: an unscripted market is a 502."""
    assert client.get("/stocks/live", params={"ticker": "AAPL"}).status_code == 502


def test_the_real_transport_asks_yahoos_chart_api_for_the_escaped_symbol(monkeypatch):
    seen = {}

    class Reply:
        status_code = 200

        def json(self):
            return {"chart": {"result": []}}

    def fake_get(url, params, headers, timeout):
        seen.update(url=url, params=params, timeout=timeout, agent=headers["User-Agent"])
        return Reply()

    import httpx
    monkeypatch.setattr(httpx, "get", fake_get)
    assert stocks.yahoo_transport()("^NSEI", {"interval": "1m", "range": "1d"}) == (200, {"chart": {"result": []}})
    assert seen["url"] == "https://query1.finance.yahoo.com/v8/finance/chart/%5ENSEI"
    assert seen["params"] == {"interval": "1m", "range": "1d"}
    assert seen["timeout"] == stocks.UPSTREAM_TIMEOUT_SECONDS
    assert json.dumps(seen["agent"])  # a generic client name, nothing about the user


def test_a_span_over_ten_years_is_refused_before_asking_yahoo(market, yahoo):
    """OC review (PR #35, Low): 1970..2100 built and cached a huge answer."""
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30")], [1.0])
    c = market("ana")
    r = c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": "1970-01-02", "end_date": "2100-01-01"})
    assert (r.status_code, r.json()) == (400, {"detail": "range-too-long"})
    assert yahoo.calls == []
    # The app's widest range (3Y) and up to ten years are fine.
    end = date(2026, 12, 5)
    widest = end - timedelta(days=stocks.MAX_SPAN_DAYS)
    for start in (date(2023, 12, 5), widest):
        assert c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": str(start), "end_date": str(end)}).status_code == 200
    too_wide = widest - timedelta(days=1)
    assert c.get("/stocks/historical", params={"ticker": "AAPL", "start_date": str(too_wide), "end_date": str(end)}).status_code == 400


def test_the_cache_is_bounded_by_bars_held_not_only_by_entries(market, yahoo, monkeypatch):
    """OC review (PR #35, round 2, Low): 512 ten-year answers could hold a GB."""
    monkeypatch.setattr(stocks, "CACHE_BARS", 5)
    yahoo.reply = lambda t, p: chart([ts("2026-12-04 09:30"), ts("2026-12-04 09:31")], [1.0, 2.0])  # 2 bars
    c = market("ana")
    for ticker in ("A", "B", "C"):  # 6 bars > 5: A is dropped
        c.get("/stocks/live", params={"ticker": ticker})
    assert len(yahoo.calls) == 3
    c.get("/stocks/live", params={"ticker": "C"})
    c.get("/stocks/live", params={"ticker": "B"})
    assert len(yahoo.calls) == 3  # still cached
    c.get("/stocks/live", params={"ticker": "A"})
    assert len(yahoo.calls) == 4  # evicted, fetched again
