import asyncio
import logging
import re
from dataclasses import dataclass

import httpx

from .async_api_client import Cooldown, InvalidResponse
from .auth import ClientCredentials
from .money import to_minor

logger = logging.getLogger(__name__)


@dataclass(slots=True)
class Account:
    number: str
    credentials: ClientCredentials
    balance: int
    reserved: int = 0
    quarantined: bool = False

    @property
    def available(self):
        return 0 if self.quarantined else max(0, self.balance - self.reserved)


class ClientPool:
    """All account mutations run on one event loop, with no await inside a mutation."""

    def __init__(self, api, cache):
        self.api = api
        self.cache = cache
        self.clients = {}
        self.accounts = {}

    async def initialize(self, credentials, count, rng, concurrency):
        selected = rng.sample(sorted(credentials, key=lambda item: item.username), count)
        pending = iter(selected)
        results = {}

        async def load():
            for selected_client in pending:
                try:
                    token = await self.cache.get_token(selected_client)
                    accounts = await self.api.get_accounts(token)
                    results[selected_client.username] = self.active_accounts(accounts, selected_client)
                except (httpx.HTTPError, Cooldown, InvalidResponse, ValueError):
                    # An individual broken synthetic account need not prevent starting a run.
                    continue

        async with asyncio.TaskGroup() as group:
            for _ in range(min(count, concurrency)):
                group.create_task(load())

        for login in sorted(results):
            accounts = results[login]
            if accounts:
                self.clients[login] = tuple(item.number for item in accounts)
                for account in accounts:
                    if account.number in self.accounts:
                        raise ValueError("duplicate account in the client pool")
                    self.accounts[account.number] = account
        logger.info("Active clients %d/%d, accounts %d", len(self.clients), count, len(self.accounts))
        if len(self.accounts) < 2 or not any(account.available for account in self.accounts.values()):
            raise ValueError("client pool needs two active RUB accounts and a funded sender")

    @staticmethod
    def active_accounts(accounts, credentials):
        result = []
        for data in accounts:
            if not isinstance(data, dict):
                raise InvalidResponse("invalid account")
            if data.get("status") != "ACTIVE" or data.get("currency") != "RUB":
                continue
            number = data.get("number")
            if not isinstance(number, str) or not re.fullmatch(r"[0-9]{20}", number):
                raise InvalidResponse("invalid account number")
            balance = to_minor(data.get("balance"), allow_zero=True)
            result.append(Account(number, credentials, balance))
        return sorted(result, key=lambda item: item.number)

    def transfer_limit(self, sender):
        return self.accounts[sender].available

    def alternate_route(self, sender, recipient):
        """Keep normal traffic flowing when an initially funded source is exhausted."""
        owner = self.accounts[sender].credentials.username
        for number in self.clients[owner]:
            if number != recipient and self.accounts[number].available:
                return number, recipient
        for number, account in self.accounts.items():
            if number != recipient and account.available:
                return number, recipient
        if self.accounts[recipient].available:
            return recipient, sender
        return sender, recipient

    def reserve(self, sender, amount):
        account = self.accounts[sender]
        if not 0 < amount <= account.available:
            return False
        account.reserved += amount
        return True

    def settle(self, sender, recipient, amount, *, completed=False, unresolved=False):
        source = self.accounts[sender]
        if not 0 < amount <= source.reserved:
            raise RuntimeError("reservation invariant violated")
        if unresolved:
            # Keep the hold and stop new debits. No snapshot proves an unknown POST absent.
            source.quarantined = True
            return
        source.reserved -= amount
        if completed:
            source.balance -= amount
            self.accounts[recipient].balance += amount
