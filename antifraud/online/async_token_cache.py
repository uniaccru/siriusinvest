import asyncio
import time

from dataclasses import dataclass, field

from .auth import ClientCredentials
from .async_api_client import AsyncBankAPIClient


@dataclass
class CachedToken:
    access_token: str = field(repr=False)
    expires_at: float


class AsyncTokenCache:

    def __init__(self, api: AsyncBankAPIClient):
        self.api = api

        # Хранилище JWT-токенов
        self.tokens: dict[str, CachedToken] = {}

        # Отдельная блокировка для каждого клиента
        self.locks: dict[str, asyncio.Lock] = {}

        # Обновляем токен за 30 секунд до истечения
        self.refresh_margin = 30

        # Общая блокировка авторизации
        self.login_lock = asyncio.Lock()

        # Интервал между авторизациями
        # Учитываем ограничение 10 login-запросов в минуту
        self.login_interval = 6.1
        self.last_login = None

    async def get_token(
        self,
        credentials: ClientCredentials
    ) -> str:

        username = credentials.username

        # Создаём индивидуальную блокировку
        lock = self.locks.setdefault(
            username,
            asyncio.Lock()
        )

        async with lock:

            # Проверяем кеш
            cached = self.tokens.get(username)
            now = time.monotonic()

            if cached is not None:
                if now < cached.expires_at - self.refresh_margin:
                    return cached.access_token

            # Ограничиваем частоту авторизации
            async with self.login_lock:

                if self.last_login is not None:
                    elapsed = (
                        time.monotonic() - self.last_login
                    )

                    delay = self.login_interval - elapsed

                    if delay > 0:
                        await asyncio.sleep(delay)

                self.last_login = time.monotonic()

                # Получаем новый JWT
                result = await self.api.login(credentials)

                token = result["accessToken"]
                ttl = result["expiresInSeconds"]

                # Сохраняем токен
                self.tokens[username] = CachedToken(
                    access_token=token,
                    expires_at=self.last_login + ttl
                )

                return token

    def invalidate(self, username: str):
        self.tokens.pop(username, None)

    def clear(self):
        self.tokens.clear()