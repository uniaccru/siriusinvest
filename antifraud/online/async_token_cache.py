import asyncio
import time
from collections import Counter
from dataclasses import dataclass, field


@dataclass(frozen=True, slots=True)
class CachedToken:
    access_token: str = field(repr=False)
    refresh_at: float


class AsyncTokenCache:
    def __init__(self, api):
        self.api = api
        self.tokens = {}
        self.locks = {}
        self.stats = Counter(hits=0, misses=0, logins=0)

    async def get_token(self, credentials):
        username = credentials.username
        lock = self.locks.setdefault(username, asyncio.Lock())
        async with lock:
            cached = self.tokens.get(username)
            now = time.monotonic()
            if cached and now < cached.refresh_at:
                self.stats["hits"] += 1
                return cached.access_token
            self.stats["misses"] += 1
            result = await self.api.login(credentials)
            self.stats["logins"] += 1
            ttl = result["expiresInSeconds"]
            token = result["accessToken"]
            self.tokens[username] = CachedToken(token, now + ttl - min(30, ttl * 0.1))
            return token

    def invalidate(self, username, token=None):
        cached = self.tokens.get(username)
        if cached and (token is None or cached.access_token == token):
            del self.tokens[username]

    def report(self):
        return dict(self.stats) | {"login_requests": self.api.login_requests}

    def clear(self):
        self.tokens.clear()
        self.locks.clear()
