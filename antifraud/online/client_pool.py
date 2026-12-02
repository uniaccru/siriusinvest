import random

from dataclasses import dataclass

from .auth import ClientCredentials
from .async_api_client import AsyncBankAPIClient
from .async_token_cache import AsyncTokenCache


@dataclass
class ActiveClient:
    credentials: ClientCredentials
    accounts: list[dict]


class ClientPool:

    def __init__(
        self,
        api: AsyncBankAPIClient,
        cache: AsyncTokenCache
    ):
        self.api = api
        self.cache = cache

        # Список активных клиентов
        self.clients: list[ActiveClient] = []

    async def initialize(
        self,
        credentials: list[ClientCredentials],
        count: int = 5
    ):
        # Выбираем случайных клиентов
        selected = random.sample(
            credentials,
            min(count, len(credentials))
        )

        for client in selected:

            # Получаем JWT
            token = await self.cache.get_token(client)

            # Получаем банковские счета
            accounts = await self.api.get_accounts(token)

            # Оставляем только активные рублёвые счета
            active_accounts = [
                account for account in accounts
                if account["status"] == "ACTIVE"
                and account["currency"] == "RUB"
            ]

            if active_accounts:
                self.clients.append(
                    ActiveClient(
                        credentials=client,
                        accounts=active_accounts
                    )
                )

            print(
                f"Initialized clients: "
                f"{len(self.clients)}/{count}"
            )

    def get_sender(self):
        # Выбираем счета с достаточным балансом
        available = [
            (client, account)
            for client in self.clients
            for account in client.accounts
            if account["balance"] >= 100
        ]

        if not available:
            raise RuntimeError("No available senders")

        return random.choice(available)

    def get_recipient(self, sender_account: str):

        # Исключаем счёт отправителя
        available = [
            account
            for client in self.clients
            for account in client.accounts
            if account["number"] != sender_account
        ]

        if not available:
            raise RuntimeError("No available recipients")

        return random.choice(available)

    def total_accounts(self) -> int:
        return sum(
            len(client.accounts)
            for client in self.clients
        )