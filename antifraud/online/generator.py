import asyncio
import time
from .labels import LabelStore

import httpx

from .async_api_client import AsyncBankAPIClient
from .async_token_cache import AsyncTokenCache
from .client_pool import ClientPool
from .scenarios import generate_transaction


class TransactionGenerator:

    def __init__(
        self,
        api: AsyncBankAPIClient,
        cache: AsyncTokenCache,
        pool: ClientPool
    ):
        self.api = api
        self.cache = cache
        self.pool = pool
        self.label_store = LabelStore()

        # Счётчики операций
        self.total = 0
        self.completed = 0
        self.challenged = 0
        self.rejected = 0
        self.failed = 0
        self.errors = 0
        self.other = 0
        self.fraud_rate = 0.0

    async def send_transaction(self):

        # Выбираем отправителя и получателя
        client, sender = self.pool.get_sender()

        recipient = self.pool.get_recipient(
            sender["number"]
        )

       # Генерируем транзакцию с заданной вероятностью fraud
        tx = generate_transaction(
            from_account=sender["number"],
            to_account=recipient["number"],
            balance=sender["balance"],
            fraud_rate=self.fraud_rate if sender["balance"] >= 10000 else 0.0
        )

        # Получаем JWT из кеша
        token = await self.cache.get_token(
            client.credentials
        )

        start = time.perf_counter()
        self.total += 1

        try:
            # Отправляем подписанный перевод
            result = await self.api.create_transfer(
                credentials=client.credentials,
                token=token,
                from_account=tx.from_account,
                to_account=tx.to_account,
                amount=tx.amount,
                currency=tx.currency,
                idempotency_key=tx.idempotency_key
            )

            latency = (
                time.perf_counter() - start
            ) * 1000

            status = result["status"]
            self.label_store.save(tx, result)

            if status == "COMPLETED":
                self.completed += 1

                # Обновляем локальные балансы
                sender["balance"] -= tx.amount
                recipient["balance"] += tx.amount

            elif status == "CHALLENGED":
                self.challenged += 1

            elif status == "REJECTED":
                self.rejected += 1

            elif status == "FAILED":
                self.failed += 1

            else:
                self.other += 1

            print(
                f"TX #{self.total} | "
                f"{tx.amount} RUB | "
                f"{tx.scenario} | "
                f"fraud={int(tx.is_fraud)} | "
                f"{status} | "
                f"{latency:.2f} ms"
            )

        except httpx.HTTPError as error:
            self.errors += 1

            print(
                f"HTTP ERROR #{self.total} | "
                f"{type(error).__name__} | "
                f"key={tx.idempotency_key}"
            )

            # При неопределённом результате
            # останавливаем первоначальный тест
            raise

    async def run(
        self,
        rps: int = 1,
        duration: int = 10
    ):

        if rps <= 0 or duration <= 0:
            raise ValueError("Invalid run settings")

        interval = 1 / rps
        start = time.monotonic()

        print("\n--- SIMULATION STARTED ---\n")

        try:
            while time.monotonic() - start < duration:

                tick = time.monotonic()

                await self.send_transaction()

                elapsed = time.monotonic() - tick

                await asyncio.sleep(
                    max(0, interval - elapsed)
                )

        finally:
            elapsed = time.monotonic() - start

            print("\n--- SIMULATION RESULTS ---")
            print("Total:", self.total)
            print("Completed:", self.completed)
            print("Challenged:", self.challenged)
            print("Rejected:", self.rejected)
            print("Failed:", self.failed)
            print("Other:", self.other)
            print("Errors:", self.errors)
            print("Duration:", round(elapsed, 2))
            print("Actual RPS:", round(
                self.total / max(elapsed, 0.001), 2
            ))