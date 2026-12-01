import time
import asyncio
import httpx

async def make_request(client, payload):
    t0 = time.perf_counter()
    r = await client.post("http://127.0.0.1:8000/v1/score", json=payload)
    return (time.perf_counter() - t0) * 1000, r.status_code

async def main():
    payload = {
        "transaction_id": "tx-1",
        "initiator_id": "u-1",
        "from_account_id": "a-1",
        "to_account_id": "a-2",
        "amount": 60000.0,
        "currency": "RUB",
        "created_at": "2026-12-01T03:00:00Z"
    }
    
    async with httpx.AsyncClient(timeout=10.0) as client:
        print("Отправка 20 конкурентных запросов...")
        t0 = time.perf_counter()
        tasks = [make_request(client, payload) for _ in range(20)]
        results = await asyncio.gather(*tasks)
        total_time = (time.perf_counter() - t0) * 1000
        
        latencies = [r[0] for r in results]
        print(f"Всего 20 запросов выполнено за: {total_time:.2f} мс")
        print(f"Средняя задержка одного запроса: {sum(latencies)/len(latencies):.2f} мс")
        print(f"Максимальная: {max(latencies):.2f} мс")
        print(f"Пропускная способность: {20 / (total_time/1000):.0f} RPS")

if __name__ == "__main__":
    asyncio.run(main())
