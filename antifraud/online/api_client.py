import httpx
import json
import uuid
from .config import OnlineConfig
from .auth import ClientCredentials, sign_request


class BankAPIClient:

    def __init__(self, config: OnlineConfig):
        self.config = config

        # Создаём HTTP-клиент
        self.client = httpx.Client(
            base_url=config.base_url,
            timeout=config.timeout,
            trust_env=False
        )

    def health_check(self) -> bool:
        # Проверяем доступность Java-бэкенда
        response = self.client.get("/actuator/health")

        return (
            response.status_code == 200
            and response.json().get("status") == "UP"
        )

    def login(self, credentials: ClientCredentials) -> dict:
        # Отправляем логин и пароль в Java API
        response = self.client.post(
            "/api/auth/login",
            json={
                "username": credentials.username,
                "password": credentials.password
            }
        )

        # Проверяем успешность запроса
        response.raise_for_status()

        # Возвращаем ответ с JWT-токеном
        return response.json()

    def get_accounts(self, token: str):
        # Запрашиваем счета авторизованного клиента
        response = self.client.get(
            "/api/accounts",
            headers={
                "Authorization": f"Bearer {token}"
            }
        )

        # Проверяем успешность запроса
        response.raise_for_status()

        # Возвращаем список счетов
        return response.json()

    def create_transfer(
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

        # Преобразуем JSON в байты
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

        # Добавляем JWT и ключ идемпотентности
        headers.update({
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
            "Idempotency-Key": (
                idempotency_key or str(uuid.uuid4())
            )
        })

        # Отправляем подписанный запрос
        response = self.client.post(
            path,
            content=body,
            headers=headers
        )

        response.raise_for_status()

        return response.json()

    def close(self):
        # Закрываем HTTP-соединение
        self.client.close()
