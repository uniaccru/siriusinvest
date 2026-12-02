import httpx
import json
import uuid

from .config import OnlineConfig
from .auth import ClientCredentials, sign_request


class AsyncBankAPIClient:

    def __init__(self, config: OnlineConfig):
        self.config = config

        # Пул HTTP-соединений
        limits = httpx.Limits(
            max_connections=50,
            max_keepalive_connections=20
        )

        # Асинхронный HTTP-клиент
        self.client = httpx.AsyncClient(
            base_url=config.base_url,
            timeout=config.timeout,
            limits=limits,
            trust_env=False
        )

    async def health_check(self) -> bool:
        response = await self.client.get(
            "/actuator/health"
        )

        return (
            response.status_code == 200
            and response.json().get("status") == "UP"
        )

    async def login(
        self,
        credentials: ClientCredentials
    ) -> dict:

        response = await self.client.post(
            "/api/auth/login",
            json={
                "username": credentials.username,
                "password": credentials.password
            }
        )

        response.raise_for_status()

        return response.json()

    async def get_accounts(self, token: str):
        response = await self.client.get(
            "/api/accounts",
            headers={
                "Authorization": f"Bearer {token}"
            }
        )

        response.raise_for_status()

        return response.json()

    async def create_transfer(
        self,
        credentials: ClientCredentials,
        token: str,
        from_account: str,
        to_account: str,
        amount: int,
        currency: str = "RUB",
        idempotency_key: str | None = None
    ) -> dict:

        path = "/api/transfers"

        # Формируем данные перевода
        payload = {
            "fromAccount": from_account,
            "toAccount": to_account,
            "amount": amount,
            "currency": currency
        }

        # Сериализуем тело запроса
        body = json.dumps(
            payload,
            separators=(",", ":")
        ).encode("utf-8")

        # Формируем HMAC-подпись
        headers = sign_request(
            secret=credentials.hmac_secret,
            method="POST",
            path=path,
            body=body
        )

        # Добавляем JWT и Idempotency-Key
        headers.update({
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "Idempotency-Key": (
                idempotency_key or str(uuid.uuid4())
            )
        })

        # Асинхронно отправляем запрос
        response = await self.client.post(
            path,
            content=body,
            headers=headers
        )

        response.raise_for_status()

        return response.json()

    async def close(self):
        await self.client.aclose()