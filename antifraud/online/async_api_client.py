import json
import uuid
from decimal import Decimal

import httpx

from .auth import ClientCredentials, sign_request
from .config import OnlineConfig
from .money import format_minor, to_minor
from .rate_limiter import RequestLimiter

TRANSFER_PATH = "/api/transfers"


class Cooldown(Exception):
    """The request was not sent because of the server's cooldown."""


class InvalidResponse(Exception):
    """The server response did not match the Banking API contract."""


def parse_json(response):
    try:
        return json.loads(response.content, parse_float=Decimal)
    except (ValueError, UnicodeDecodeError):
        raise InvalidResponse("invalid JSON response") from None


def error_code(response):
    try:
        result = parse_json(response)
    except InvalidResponse:
        return None
    return result.get("code") if isinstance(result, dict) else None


class AsyncBankAPIClient:
    def __init__(self, config: OnlineConfig, *, transport=None):
        self.config = config
        self.client = httpx.AsyncClient(
            base_url=config.base_url, timeout=config.timeout, trust_env=False,
            transport=transport,
            limits=httpx.Limits(max_connections=config.connections,
                                max_keepalive_connections=config.connections),
        )
        self.limiter = RequestLimiter(50 if config.mode == "bank" else None)
        self.login_limiter = RequestLimiter(1 / 6.4 if config.mode == "bank" else None)
        self.transfer_limiter = RequestLimiter(config.tps * 1.15 if config.mode == "mock" else None)
        self.login_requests = 0

    async def request(self, method, path, *, observer=None, signing_secret=None, **options):
        request = self.client.build_request(method, path, **options)
        is_login = path == "/api/auth/login"
        if is_login and not await self.login_limiter.acquire(max_wait=7):
            raise Cooldown
        if signing_secret is not None and not await self.transfer_limiter.acquire(max_wait=2):
            raise Cooldown
        if not await self.limiter.acquire(max_wait=2):
            raise Cooldown
        if signing_secret is not None:
            request.headers.update(sign_request(signing_secret, method, path, request.content))
        if observer:
            observer.sent()
        if is_login:
            self.login_requests += 1
        response = await self.client.send(request)
        if observer:
            observer.received(response.status_code)
        if response.status_code == 429:
            retry_after = response.headers.get("Retry-After")
            self.limiter.defer(retry_after)
            if is_login:
                self.login_limiter.defer(retry_after)
        return response

    async def health_check(self):
        response = await self.request("GET", "/actuator/health")
        response.raise_for_status()
        result = parse_json(response)
        return isinstance(result, dict) and result.get("status") == "UP"

    async def login(self, credentials: ClientCredentials):
        response = await self.request(
            "POST", "/api/auth/login",
            json={"username": credentials.username, "password": credentials.password},
        )
        response.raise_for_status()
        data = parse_json(response)
        if (not isinstance(data, dict) or not isinstance(data.get("accessToken"), str)
                or not data["accessToken"] or type(data.get("expiresInSeconds")) is not int
                or data["expiresInSeconds"] < 1):
            raise InvalidResponse("invalid login response")
        return data

    async def get_accounts(self, token: str):
        response = await self.request("GET", "/api/accounts", headers=self.bearer(token))
        response.raise_for_status()
        data = parse_json(response)
        if not isinstance(data, list):
            raise InvalidResponse("invalid accounts response")
        return data

    @staticmethod
    def bearer(token):
        return {"Authorization": f"Bearer {token}"}

    @staticmethod
    def transfer_body(from_account, to_account, amount_minor, currency):
        fields = json.dumps(
            {"fromAccount": from_account, "toAccount": to_account, "currency": currency},
            separators=(",", ":"), ensure_ascii=True,
        )
        return (fields[:-1] + ',"amount":' + format_minor(amount_minor) + "}").encode("utf-8")

    async def post_transfer(self, credentials, token, body, key, observer=None):
        # Sign after pacing, immediately before sending, preserving the original body.
        headers = self.bearer(token) | {"Content-Type": "application/json", "Idempotency-Key": key}
        return await self.request(
            "POST", TRANSFER_PATH, content=body, headers=headers,
            observer=observer, signing_secret=credentials.hmac_secret,
        )

    async def create_transfer(self, credentials, token, from_account, to_account,
                              amount, currency="RUB", idempotency_key=None):
        body = self.transfer_body(from_account, to_account, to_minor(amount), currency)
        response = await self.post_transfer(credentials, token, body, idempotency_key or str(uuid.uuid4()))
        response.raise_for_status()
        return parse_json(response)

    async def get_transfer(self, token, *, transfer_id=None, key=None):
        if transfer_id:
            path = f"{TRANSFER_PATH}/{uuid.UUID(transfer_id)}"
            response = await self.request("GET", path, headers=self.bearer(token))
        elif self.config.mode == "mock" and key:
            response = await self.request(
                "GET", f"{TRANSFER_PATH}/lookup", headers=self.bearer(token), params={"key": key},
            )
        else:
            return None
        response.raise_for_status()
        return parse_json(response)

    async def close(self):
        await self.client.aclose()
