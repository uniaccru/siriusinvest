import asyncio
import argparse

from .config import OnlineConfig
from .auth import load_credentials
from .async_api_client import AsyncBankAPIClient
from .async_token_cache import AsyncTokenCache
from .client_pool import ClientPool
from .generator import TransactionGenerator


def parse_args():

    parser = argparse.ArgumentParser(
        description="Bank Online Transaction Generator"
    )

    parser.add_argument("--rps", type=int, default=1)
    parser.add_argument("--duration", type=int, default=10)
    parser.add_argument("--clients", type=int, default=5)
    parser.add_argument("--fraud-rate", type=float, default=0.01)

    args = parser.parse_args()

    if not 1 <= args.rps <= 50:
        parser.error("RPS must be between 1 and 50")

    if args.duration <= 0:
        parser.error("Duration must be positive")

    if not 2 <= args.clients <= 50:
        parser.error("Clients must be between 2 and 50")

    if not 0 <= args.fraud_rate <= 1:
        parser.error("Fraud rate must be between 0 and 1")

    return args


async def main():

    args = parse_args()
    config = OnlineConfig()

    credentials = load_credentials(
        config.credentials_path
    )

    api = AsyncBankAPIClient(config)
    cache = AsyncTokenCache(api)
    pool = ClientPool(api, cache)

    try:
        if not await api.health_check():
            raise RuntimeError("Bank API unavailable")

        print("\n--- CONFIGURATION ---")
        print("Target RPS:", args.rps)
        print("Duration:", args.duration)
        print("Clients:", args.clients)
        print("Fraud rate:", args.fraud_rate * 100, "%")

        await pool.initialize(
            credentials,
            count=args.clients
        )

        generator = TransactionGenerator(
            api=api,
            cache=cache,
            pool=pool
        )

        generator.fraud_rate = args.fraud_rate

        await generator.run(
            rps=args.rps,
            duration=args.duration
        )

    finally:
        cache.clear()
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())