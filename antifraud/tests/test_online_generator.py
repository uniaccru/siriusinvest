import asyncio
import csv
import hashlib
import hmac
import random
import time
from collections import Counter
from dataclasses import replace
from itertools import pairwise
from uuid import uuid4

import httpx
import pytest
import pytest_asyncio
from online.async_api_client import AsyncBankAPIClient
from online.async_token_cache import AsyncTokenCache
from online.auth import load_credentials, sign_request
from online.client_pool import ClientPool
from online.config import OnlineConfig
from online.generator import TransactionGenerator
from online.labels import LabelStore
from online.main import parse_args
from online.metrics import Latency, MetricsCollector
from online.mock_api import MockConfig, create_app, generate_credentials
from online.money import format_minor, to_minor
from online.rate_limiter import RequestLimiter, Schedule
from online.scenarios import SCENARIOS, WEIGHTS, ScenarioGenerator
from prometheus_client import CollectorRegistry, generate_latest


def test_cli():
    assert parse_args([]).mode == "bank"
    assert parse_args([]).tps == 1
    assert parse_args(["--mode", "mock", "--rps", "100", "--duration", "0"]).tps == 100
    assert parse_args(["--tps", "5"]).tps == 5
    assert parse_args(["--rps", "50", "--bank-load-approved"]).tps == 50
    assert parse_args(["--base-url", "http://host.docker.internal:8080", "--allow-test-host"]).allow_test_host
    for args in [
        ["--rps", "51"], ["--rps", "25"], ["--mode", "mock", "--rps", "101"], ["--clients", "1"],
        ["--queue-size", "0"], ["--timeout", "nan"], ["--fraud-rate", "nan"],
        ["--base-url", "https://example.test"], ["--base-url", "http://127.0.0.1:8080/api"],
        ["--mode", "mock", "--base-url", "https://example.test", "--allow-test-host"],
    ]:
        with pytest.raises(SystemExit):
            parse_args(args)


@pytest.mark.parametrize("value", ["-1", "0", "nan", "inf", "0.001", "1000000000000000.00", True, None])
def test_money_validation(value):
    with pytest.raises(ValueError):
        to_minor(value)


def test_money_exact_serialization():
    assert to_minor("999999999999999.99") == 99_999_999_999_999_999
    assert to_minor("1.020") == 102
    assert to_minor("0.00", allow_zero=True) == 0
    assert format_minor(1) == "0.01"
    body = AsyncBankAPIClient.transfer_body("one", "two", 99_999_999_999_999_999, "RUB")
    assert b'"amount":999999999999999.99' in body
    assert b"is_fraud" not in body and b"scenario" not in body
    with pytest.raises(ValueError):
        AsyncBankAPIClient.transfer_body("one", "two", True, "RUB")


def test_hmac_exact_payload_and_nonce(monkeypatch):
    monkeypatch.setattr("online.auth.time.time", lambda: 1700000000)
    body = b'{"a":1.00}'
    headers = sign_request("unit-test-value", "post", "/api/transfers", body)
    assert len(headers["X-Nonce"]) == 32
    canonical = "\n".join(("1700000000", headers["X-Nonce"], "POST", "/api/transfers",
                           hashlib.sha256(body).hexdigest())).encode()
    assert headers["X-Signature"] == hmac.new(b"unit-test-value", canonical, hashlib.sha256).hexdigest()
    assert headers["X-Nonce"] != sign_request("unit-test-value", "post", "/api/transfers", body)["X-Nonce"]


def test_schedule_skips_missed_slots_without_catchup():
    schedule = Schedule(100, 1, 100)
    assert schedule.claim(100) == (0, (0, 100))
    assert schedule.claim(100.065) == (5, (6, 100.06))
    assert schedule.claim(100.066) == (0, None)
    assert schedule.claim(101.0) == (93, None)


@pytest.mark.asyncio
async def test_request_limiter_spacing_and_cooldown():
    limiter = RequestLimiter(50)
    sent = []
    async def client():
        assert await limiter.acquire()
        sent.append(time.monotonic())

    await asyncio.gather(*(client() for _ in range(5)))
    assert all(b - a >= .019 for a, b in pairwise(sent))
    limiter.defer("0.08")
    assert not await limiter.acquire(max_wait=.005)
    start = time.monotonic()
    assert await limiter.acquire(max_wait=.5)
    assert time.monotonic() - start >= .07


def test_latencies_and_prometheus_cardinality():
    metric = Latency()
    assert metric.percentile(.99) is None
    for sample in range(1, 101):
        metric.observe(sample)
    report = metric.report()
    assert (report["min"], report["max"], report["mean"]) == (1, 100, 50.5)
    for name, value in (("p50", 50), ("p95", 95), ("p99", 99)):
        assert value <= report[name] <= value * 1.05
    registry = CollectorRegistry(auto_describe=False)
    registry.register(MetricsCollector(100))
    output = generate_latest(registry).decode()
    for name in ("online_operations_total", "online_latency_seconds_bucket", "online_target_rps",
                 "online_process_cpu_seconds_total", "online_active_workers"):
        assert name in output
    for high_cardinality_label in ("username=", "idempotency_key=", "transfer_id="):
        assert high_cardinality_label not in output


@pytest_asyncio.fixture
async def mock_setup(tmp_path):
    factory = []

    async def create(mock_config=None, **overrides):
        path = tmp_path / f"credentials-{len(factory)}.tsv"
        generate_credentials(path, 8)
        credentials = load_credentials(path)
        app = create_app(credentials, mock_config or MockConfig())
        config = replace(OnlineConfig(mode="mock", timeout=.2, tps=100, clients=8, workers=4,
                                      connections=4, queue_size=2, duration=1), **overrides)
        api = AsyncBankAPIClient(config, transport=httpx.ASGITransport(app=app))
        factory.append(api)
        cache = AsyncTokenCache(api)
        pool = ClientPool(api, cache)
        await pool.initialize(credentials, 8, random.Random(config.seed), config.workers)
        return config, api, cache, pool, app

    yield create
    for api in factory:
        await api.close()


@pytest.mark.asyncio
async def test_jwt_cache_single_flight_and_compare_invalidate(mock_setup):
    _, api, cache, pool, app = await mock_setup()
    credentials = next(iter(pool.accounts.values())).credentials
    previous = cache.tokens[credentials.username].access_token
    assert app.state.logins == 8
    cache.invalidate(credentials.username, previous)
    tokens = await asyncio.gather(*(cache.get_token(credentials) for _ in range(25)))
    assert app.state.logins == 9
    assert len(set(tokens)) == 1
    assert tokens[0] != previous
    cache.invalidate(credentials.username, previous)
    assert await cache.get_token(credentials) == tokens[0]
    assert app.state.logins == 9
    cache.tokens[credentials.username] = replace(cache.tokens[credentials.username], refresh_at=0)
    assert await cache.get_token(credentials) != tokens[0]
    assert app.state.logins == api.login_requests == cache.report()["login_requests"] == 10


def test_mock_credentials_per_run(tmp_path):
    path = tmp_path / "credentials.tsv"
    generate_credentials(path, 2)
    assert path.stat().st_mode & 0o777 == 0o600
    with pytest.raises(FileExistsError):
        generate_credentials(path, 2)
    credentials = load_credentials(path)
    assert "password" not in repr(credentials[0])
    assert credentials[0].password not in repr(credentials[0])


@pytest.mark.asyncio
async def test_scenario_reproducibility_weights_profiles_and_groups(mock_setup):
    _, _, _, pool, _ = await mock_setup()
    first = ScenarioGenerator(pool, 42, .20)
    second = ScenarioGenerator(pool, 42, .20)
    rows = [first.next(index) for index in range(18000)]
    assert rows == [second.next(index) for index in range(18000)]
    counts = Counter(row.scenario for row in rows)
    fraud = sum(counts[label] for label in SCENARIOS)
    assert fraud / len(rows) == pytest.approx(.20, abs=.02)
    for label, weight in zip(SCENARIOS, WEIGHTS, strict=True):
        assert counts[label] / fraud == pytest.approx(weight / 100, abs=.035)
    assert set(first.profiles.values()) == {"ordinary", "active", "infrequent", "large_transfers"}
    assert all(row.from_account != row.to_account and 0 < row.amount_minor <= 5_000_000 for row in rows)
    followups = [row for row in rows if row.event_group is not None and row.event_group != row.index]
    assert all(row.index == row.event_group + 1 for row in followups)
    assert all(row.from_account == rows[row.event_group].to_account
               for row in followups if row.scenario == "money_mule")
    assert all(row.from_account == rows[row.event_group].from_account
               for row in followups if row.scenario == "rapid_transfers")
    assert any(row.is_fraud and row.amount_minor < 100_000 for row in rows)
    assert any(not row.is_fraud and row.amount_minor > 500_000 for row in rows)


@pytest.mark.asyncio
async def test_reservations_atomic_and_quarantine(mock_setup):
    _, _, _, pool, _ = await mock_setup()
    source, target = list(pool.accounts)[:2]
    pool.accounts[source].balance = 100
    initial = pool.accounts[target].balance

    async def reserve():
        await asyncio.sleep(0)
        return pool.reserve(source, 60)

    assert await asyncio.gather(reserve(), reserve()) == [True, False]
    pool.settle(source, target, 60)
    assert pool.accounts[source].available == 100
    assert pool.reserve(source, 60)
    pool.settle(source, target, 60, completed=True)
    assert pool.accounts[source].balance == 40
    assert pool.accounts[target].balance == initial + 60
    assert pool.reserve(source, 40)
    pool.settle(source, target, 40, unresolved=True)
    assert pool.accounts[source].balance == 40
    assert pool.accounts[source].reserved == 40
    assert not pool.reserve(source, 1)
    alternative, destination = pool.alternate_route(source, target)
    assert destination == target and alternative not in {source, target}
    assert pool.accounts[alternative].available > 0


@pytest.mark.asyncio
async def test_mock_contract_idempotency_hmac_access_and_balance(mock_setup):
    _, api, cache, pool, app = await mock_setup()
    first, second = list(pool.accounts)[:2]
    credentials = pool.accounts[first].credentials
    token = await cache.get_token(credentials)
    body = api.transfer_body(first, second, 123, "RUB")
    key = uuid4().hex
    start = app.state.balances[first]
    responses = await asyncio.gather(*(api.post_transfer(credentials, token, body, key) for _ in range(6)))
    assert sorted(response.status_code for response in responses) == [200] * 5 + [201]
    transfer_id = responses[0].json()["id"]
    assert {response.json()["id"] for response in responses} == {transfer_id}
    assert app.state.balances[first] == start - 123
    assert (await api.get_transfer(token, transfer_id=transfer_id))["status"] == "COMPLETED"
    other = next(account.credentials for account in pool.accounts.values() if account.credentials != credentials)
    with pytest.raises(httpx.HTTPStatusError) as error:
        await api.get_transfer(await cache.get_token(other), transfer_id=transfer_id)
    assert error.value.response.status_code == 404
    different = api.transfer_body(first, second, 124, "RUB")
    assert (await api.post_transfer(credentials, token, different, key)).status_code == 409
    headers = sign_request(credentials.hmac_secret, "POST", "/api/transfers", body) | {
        "Authorization": f"Bearer {token}", "Idempotency-Key": uuid4().hex,
    }
    assert (await api.request("POST", "/api/transfers", content=different, headers=headers)).status_code == 401
    assert (await api.request("POST", "/api/transfers", content=body, headers=headers)).status_code == 201
    assert (await api.request("POST", "/api/transfers", content=body, headers=headers)).status_code == 401
    excessive = api.transfer_body(first, second, start, "RUB")
    response = await api.post_transfer(credentials, token, excessive, uuid4().hex)
    assert response.json()["failureReason"] == "INSUFFICIENT_FUNDS"
    assert response.json()["status"] == "FAILED"
    assert app.state.balances[first] == start - 246


async def run_generator(tmp_path, setup, *, stop_after=None):
    config, api, cache, pool, app = setup
    metrics = MetricsCollector(config.tps)
    metrics.cache = cache
    labels = LabelStore(tmp_path, queue_size=1)
    generator = TransactionGenerator(config, api, cache, pool,
                                     ScenarioGenerator(pool, 42, config.fraud_rate), labels, metrics, "test-run")
    stop = asyncio.Event()
    handle = asyncio.get_running_loop().call_later(stop_after, stop.set) if stop_after is not None else None
    try:
        await asyncio.wait_for(generator.run(stop), 4)
    finally:
        if handle:
            handle.cancel()
    with labels.path.open(newline="") as file:
        rows = list(csv.DictReader(file))
    report = metrics.report()
    assert len(rows) == report["counts"]["scheduled"] == labels.written
    assert len({row["idempotency_key"] for row in rows}) == len(rows)
    assert len({row["sequence"] for row in rows}) == len(rows)
    ids = [row["transfer_id"] for row in rows if row["transfer_id"]]
    assert len(set(ids)) == len(ids)
    assert report["queue"]["peak"] <= config.queue_size
    assert report["queue"]["backlog"] == report["workers"]["active"] == 0
    assert report["workers"]["peak"] <= config.workers
    for account in pool.accounts.values():
        assert account.reserved == 0 or account.quarantined
    return rows, report, app


@pytest.mark.asyncio
async def test_429_retries_unchanged_payload_and_nonce(tmp_path, mock_setup):
    setup = await mock_setup(MockConfig(rate_limit=1, retry_after=.05), workers=1, tps=10)
    _, api, _, _, _ = setup
    requests = []

    async def capture(request):
        if request.method == "POST" and request.url.path == "/api/transfers":
            requests.append((time.monotonic(), request.content, request.headers["Idempotency-Key"],
                             request.headers["X-Nonce"], request.headers["X-Signature"]))

    api.client.event_hooks["request"].append(capture)
    rows, report, app = await run_generator(tmp_path, setup, stop_after=.03)
    assert len(requests) == 2 and requests[0][1:3] == requests[1][1:3]
    assert requests[0][3] != requests[1][3] and requests[0][4] != requests[1][4]
    assert requests[1][0] - requests[0][0] >= .05
    assert rows[0]["http_status_code"] == "429" and rows[0]["attempts"] == "2"
    assert report["counts"]["rate_limit_errors"] == 2
    assert report["counts"]["retries"] == 1
    assert not app.state.transfers


@pytest.mark.asyncio
@pytest.mark.parametrize(("fault", "code", "resolved"), [
    ("error_500", "500", False), ("error_503", "503", False), ("error_after_commit", "503", True),
])
async def test_500_503_no_blind_retry_and_reconciliation(tmp_path, mock_setup, fault, code, resolved):
    setup = await mock_setup(MockConfig(**{fault: 1}), workers=1, tps=10)
    rows, report, app = await run_generator(tmp_path, setup, stop_after=.03)
    assert report["counts"]["retries"] == 0 and report["counts"]["http_errors"] == 1
    assert rows[0]["http_status_code"] == code
    assert rows[0]["reconciliation_status"] == ("resolved" if resolved else "unresolved")
    assert rows[0]["status"] == ("COMPLETED" if resolved else "UNRESOLVED")
    assert len(app.state.transfers) == int(resolved)


@pytest.mark.asyncio
@pytest.mark.parametrize(("fault", "status"), [
    ("challenge", "CHALLENGED"), ("reject", "REJECTED"), ("fail", "FAILED"), ("expire", "EXPIRED"),
])
async def test_business_outcomes_release_holds(tmp_path, mock_setup, fault, status):
    setup = await mock_setup(MockConfig(**{fault: 1}), workers=1, tps=10)
    rows, report, _ = await run_generator(tmp_path, setup, stop_after=.03)
    assert rows[0]["status"] == status
    assert report["statuses"][status] == 1 and report["counts"]["technical_errors"] == 0


@pytest.mark.asyncio
@pytest.mark.parametrize("mode", ["bank", "mock"])
async def test_timeout_after_commit_with_and_without_lookup(tmp_path, mock_setup, mode):
    setup = await mock_setup(MockConfig(), workers=1, tps=10)
    _, api, _, pool, app = setup
    # ASGITransport does not enforce socket timeouts. Lose the response after the
    # real handler has executed, so the reconciliation path sees the same state.
    config = replace(setup[0], mode=mode)
    api.config = config
    send = api.client.send

    async def drop_post_response(request):
        response = await send(request)
        if request.url.path == "/api/transfers" and request.method == "POST":
            raise httpx.ReadTimeout("test", request=request)
        return response

    api.client.send = drop_post_response
    rows, report, _ = await run_generator(tmp_path, (config, *setup[1:]), stop_after=.03)
    assert len(app.state.transfers) == 1
    assert report["counts"]["timeouts"] == 1
    assert report["counts"]["retries"] == 0
    resolved = mode == "mock"
    assert rows[0]["status"] == ("COMPLETED" if resolved else "UNRESOLVED")
    assert rows[0]["reconciliation_status"] == ("resolved" if resolved else "unresolved")
    assert sum(account.quarantined for account in pool.accounts.values()) == int(not resolved)


@pytest.mark.asyncio
async def test_graceful_stop_with_full_queue_and_inflight(tmp_path, mock_setup):
    setup = await mock_setup(MockConfig(delay_ms=250), workers=1, queue_size=1, shutdown_timeout=.02)
    rows, report, _ = await run_generator(tmp_path, setup, stop_after=.12)
    assert report["queue"]["peak"] == 1
    assert report["counts"]["unresolved"] >= 1
    assert report["counts"]["dropped"] >= 2
    assert {row["error_type"] for row in rows} >= {"queue_full", "shutdown"}
