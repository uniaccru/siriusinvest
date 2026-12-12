"""A single-process, in-memory server for the synthetic transfer contract."""

import argparse
import asyncio
import csv
import hashlib
import hmac
import json
import math
import os
import random
import re
import secrets
import time
from collections import deque
from dataclasses import dataclass
from datetime import UTC, datetime
from decimal import Decimal
from pathlib import Path
from uuid import uuid4

import jwt
import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, Response

from .auth import load_credentials
from .config import MOCK_CREDENTIALS, is_loopback
from .money import to_minor

TRANSFER_PATH = "/api/transfers"
ACCOUNT = re.compile(r"[0-9]{20}")
KEY = re.compile(r"[A-Za-z0-9_-]{8,64}")
NONCE = re.compile(r"[A-Za-z0-9_-]{16,64}")
MOCK_PREFIX = "mock-online-"
FAULTS = ("rate_limit", "error_500", "error_503", "timeout_after_commit", "error_after_commit",
          "challenge", "reject", "fail", "expire")


@dataclass(frozen=True)
class MockConfig:
    delay_ms: float = 0
    timeout_delay: float = 2
    retry_after: float = 0.1
    seed: int = 42
    rate_limit: float = 0
    error_500: float = 0
    error_503: float = 0
    timeout_after_commit: float = 0
    error_after_commit: float = 0
    challenge: float = 0
    reject: float = 0
    fail: float = 0
    expire: float = 0
    max_transfers: int = 200_000

    def __post_init__(self):
        if not 0 <= self.delay_ms <= 10_000 or not 0 < self.timeout_delay <= 120:
            raise ValueError("invalid mock latency")
        if not 0 <= self.retry_after <= 120 or not 1 <= self.max_transfers <= 1_000_000:
            raise ValueError("invalid mock capacity or backoff")
        odds = [getattr(self, name) for name in FAULTS]
        if any(not math.isfinite(p) or p < 0 for p in odds) or sum(odds) > 1:
            raise ValueError("mock probabilities must be non-negative and sum to at most 1")


@dataclass(slots=True)
class Transfer:
    owner: str
    body: bytes
    data: dict
    amount: int

    def response(self, status_code=200):
        return Response(numeric_json(self.data, "amount", self.amount), status_code, media_type="application/json")


def numeric_json(fields, name, minor):
    content = json.dumps(fields, separators=(",", ":"), ensure_ascii=True)
    return content[:-1] + f',"{name}":{Decimal(minor).scaleb(-2):.2f}' + "}"


def problem(status, code, headers=None, **extra):
    return JSONResponse({"status": status, "code": code, **extra}, status, headers)


def utc_now():
    return datetime.now(UTC).isoformat()


def generate_credentials(path, count):
    if not 2 <= count <= 5000:
        raise ValueError("mock credential count must be between 2 and 5000")
    path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8", newline="") as file:
        writer = csv.writer(file, delimiter="\t")
        writer.writerow(("username", "password", "hmac_secret"))
        for index in range(count):
            writer.writerow((f"{MOCK_PREFIX}{index:05d}", secrets.token_urlsafe(24), secrets.token_hex(32)))


def create_app(credentials, config=MockConfig()):
    if len(credentials) < 2 or any(not item.username.startswith(MOCK_PREFIX) for item in credentials):
        raise ValueError("mock requires generated mock-online credentials")
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    users = {item.username: item for item in credentials}
    jwt_secret = secrets.token_bytes(32)
    numbers = {
        user: tuple(f"40817{index * 2 + side:015d}" for side in range(2))
        for index, user in enumerate(sorted(users))
    }
    balances = {number: 100_000_000 for accounts in numbers.values() for number in accounts}
    transfers = {}
    keys = {}
    recent = {}
    nonces = deque()
    rng = random.Random(config.seed)
    odds = [(getattr(config, name), name) for name in FAULTS]
    # Exposed to in-process tests for independent ledger checks.
    app.state.balances = balances
    app.state.transfers = transfers
    app.state.logins = 0

    def principal(request):
        header = request.headers.get("Authorization", "")
        if not header.startswith("Bearer "):
            return None
        try:
            token = jwt.decode(header[7:], jwt_secret, algorithms=["HS256"], options={"require": ["sub", "exp"]})
            user = token["sub"]
            return user if user in users else None
        except jwt.InvalidTokenError:
            return None

    def unauthorized():
        return problem(401, "INVALID_TOKEN", {"WWW-Authenticate": 'Bearer error="invalid_token"'})

    def authentic(request, user, content):
        timestamp = request.headers.get("X-Timestamp", "")
        nonce = request.headers.get("X-Nonce", "")
        supplied = request.headers.get("X-Signature", "")
        if (not re.fullmatch(r"[0-9]{1,12}", timestamp) or abs(int(time.time()) - int(timestamp)) > 300
                or not NONCE.fullmatch(nonce) or not re.fullmatch(r"[a-fA-F0-9]{64}", supplied)):
            return False
        canonical = "\n".join((timestamp, nonce, "POST", TRANSFER_PATH, hashlib.sha256(content).hexdigest()))
        expected = hmac.new(users[user].hmac_secret.encode(), canonical.encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, supplied.lower()):
            return False
        now = time.monotonic()
        while nonces and nonces[0][0] <= now:
            _, prior = nonces.popleft()
            recent.pop(prior, None)
        pair = (user, nonce)
        if pair in recent or len(recent) >= 200_000:
            return False
        # A future-dated request can be valid for up to another 10 minutes.
        recent[pair] = True
        nonces.append((now + 601, pair))
        return True

    def select_fault():
        random_value = rng.random()
        for probability, fault in odds:
            random_value -= probability
            if random_value < 0:
                return fault
        return None

    @app.get("/actuator/health")
    async def health():
        return {"status": "UP"}

    @app.post("/api/auth/login")
    async def login(request: Request):
        app.state.logins += 1
        try:
            data = await request.json()
            user = users.get(data["username"])
            password = data["password"]
            if not user or not isinstance(password, str) or not hmac.compare_digest(user.password.encode(), password.encode()):
                return problem(401, "INVALID_CREDENTIALS")
        except (ValueError, KeyError, TypeError):
            return problem(400, "MALFORMED_REQUEST")
        exp = int(time.time()) + 900
        token = jwt.encode({"sub": user.username, "exp": exp, "jti": uuid4().hex}, jwt_secret, algorithm="HS256")
        return {"accessToken": token, "tokenType": "Bearer", "expiresInSeconds": 900}

    @app.get("/api/accounts")
    async def accounts(request: Request):
        user = principal(request)
        if not user:
            return unauthorized()
        views = [
            numeric_json({"number": number, "currency": "RUB", "status": "ACTIVE"}, "balance", balances[number])
            for number in numbers[user]
        ]
        return Response("[" + ",".join(views) + "]", media_type="application/json")

    def get_for(user, transfer_id):
        transfer = transfers.get(transfer_id)
        if not transfer or transfer.owner != user:
            return problem(404, "TRANSFER_NOT_FOUND")
        return transfer.response()

    @app.get("/api/transfers/lookup")
    async def lookup(request: Request, key: str):
        user = principal(request)
        return get_for(user, keys.get((user, key))) if user else unauthorized()

    @app.get("/api/transfers/{transfer_id}")
    async def status(request: Request, transfer_id: str):
        user = principal(request)
        return get_for(user, transfer_id) if user else unauthorized()

    @app.post(TRANSFER_PATH)
    async def post(request: Request):
        user = principal(request)
        if not user:
            return unauthorized()
        content = bytearray()
        async for part in request.stream():
            if len(content) + len(part) > 16 * 1024:
                return problem(413, "BODY_TOO_LARGE")
            content.extend(part)
        body = bytes(content)
        if not authentic(request, user, body):
            return problem(401, "HMAC_SIGNATURE_INVALID")
        key = request.headers.get("Idempotency-Key", "")
        if not KEY.fullmatch(key):
            return problem(400, "INVALID_IDEMPOTENCY_KEY")
        try:
            data = json.loads(body, parse_float=Decimal)
            sender, recipient = data["fromAccount"], data["toAccount"]
            raw_amount = data["amount"]
            if (not ACCOUNT.fullmatch(sender) or not ACCOUNT.fullmatch(recipient)
                    or not isinstance(raw_amount, (Decimal, int))):
                raise ValueError
            amount = to_minor(raw_amount)
        except (KeyError, TypeError, ValueError):
            return problem(400, "VALIDATION_FAILED")
        if sender == recipient or data.get("currency", "RUB") != "RUB":
            return problem(422, "INVALID_ACCOUNTS_OR_CURRENCY")
        if sender not in numbers[user]:
            return problem(403, "ACCOUNT_NOT_OWNED")
        if recipient not in balances:
            return problem(404, "ACCOUNT_NOT_FOUND")
        if config.delay_ms:
            await asyncio.sleep(config.delay_ms / 1000)
        existing = transfers.get(keys.get((user, key)))
        if existing:
            return existing.response() if existing.body == body else problem(409, "IDEMPOTENCY_CONFLICT")
        if len(transfers) >= config.max_transfers:
            return problem(503, "MOCK_CAPACITY")
        fault = select_fault()
        if fault == "rate_limit":
            return problem(429, "RATE_LIMITED", {"Retry-After": str(config.retry_after)})
        if fault in {"error_500", "error_503"}:
            return problem(int(fault[-3:]), "MOCK_ERROR")
        state = {"challenge": "CHALLENGED", "reject": "REJECTED", "fail": "FAILED",
                 "expire": "EXPIRED"}.get(fault, "COMPLETED")
        failure = None
        if state == "COMPLETED" and amount > balances[sender]:
            state, failure = "FAILED", "INSUFFICIENT_FUNDS"
        if state == "COMPLETED":
            balances[sender] -= amount
            balances[recipient] += amount
        transfer_id = str(uuid4())
        now = utc_now()
        transfer = Transfer(user, body, {
            "id": transfer_id, "status": state, "fromAccount": sender, "toAccount": recipient,
            "currency": "RUB", "failureReason": failure, "createdAt": now,
            "completedAt": now if state == "COMPLETED" else None,
        }, amount)
        keys[user, key] = transfer_id
        transfers[transfer_id] = transfer
        if fault == "timeout_after_commit":
            await asyncio.sleep(config.timeout_delay)
        if fault == "error_after_commit":
            return problem(503, "MOCK_AFTER_COMMIT", id=transfer_id)
        return transfer.response(201)

    return app


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--credentials-path", type=Path, default=os.getenv("ONLINE_CREDENTIALS", str(MOCK_CREDENTIALS)))
    parser.add_argument("--init-credentials", type=int, metavar="CLIENTS")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8081)
    parser.add_argument("--delay-ms", type=float, default=os.getenv("MOCK_DELAY_MS", "0"))
    parser.add_argument("--timeout-delay", type=float, default=2)
    parser.add_argument("--retry-after", type=float, default=0.1)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--max-transfers", type=int, default=200_000)
    for fault in FAULTS:
        parser.add_argument("--" + fault.replace("_", "-"), type=float, default=0)
    args = vars(parser.parse_args())
    path, count = args.pop("credentials_path"), args.pop("init_credentials")
    host, port = args.pop("host"), args.pop("port")
    try:
        if count is not None:
            generate_credentials(path, count)
            return
        internal = os.getenv("ONLINE_DOCKER_MOCK") == "1" and Path("/.dockerenv").is_file()
        if not is_loopback(host) and not (host == "0.0.0.0" and internal):
            raise ValueError("mock binds only to loopback or an isolated Docker network")
        if not 1 <= port <= 65535:
            raise ValueError("invalid mock port")
        app = create_app(load_credentials(path), MockConfig(**args))
    except (ValueError, OSError) as exc:
        parser.error(str(exc) if isinstance(exc, ValueError) else type(exc).__name__)
    uvicorn.run(app, host=host, port=port, access_log=False, proxy_headers=False)


if __name__ == "__main__":
    main()
