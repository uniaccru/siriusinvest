import time
from dataclasses import dataclass, field

from .auth import ClientCredentials
from .api_client import BankAPIClient


@dataclass
class CachedToken:
    access_token: str = field(repr=False)
    expires_at: float


class TokenCache:

    def __init__(self, api: BankAPIClient):
        self.api = api

        # Хранилище токенов в оперативной памяти
        self.tokens: dict[str, CachedToken] = {}

        # Обновляем токен заранее
        self.refresh_margin = 30

    def get_token(
        self,
        credentials: ClientCredentials
    ) -> str:

        username = credentials.username
        now = time.monotonic()

        # Проверяем наличие токена в кеше
        cached = self.tokens.get(username)

        # Возвращаем токен, если он ещё действителен
        if cached is not None:
            if now < cached.expires_at - self.refresh_margin:
                return cached.access_token

        # Если токена нет или он скоро истечёт,
        # авторизуем клиента
        result = self.api.login(credentials)

        token = result["accessToken"]
        ttl = result["expiresInSeconds"]

        # Сохраняем новый токен
        self.tokens[username] = CachedToken(
            access_token=token,
            expires_at=now + ttl
        )

        return token

    def invalidate(self, username: str):
        # Удаляем недействительный токен
        self.tokens.pop(username, None)

    def clear(self):
        # Очищаем кеш
        self.tokens.clear()