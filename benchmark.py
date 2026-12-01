import time
import httpx
import statistics

url = "http://127.0.0.1:8000/v1/score"
payload = {
    "transaction_id": "tx-test-1",
    "initiator_id": "u-1",
    "from_account_id": "a-1",
    "to_account_id": "a-2",
    "amount": 60000.0,  # Сумма > 50к, сработает правило
    "currency": "RUB",
    "created_at": "2026-12-01T03:00:00Z" # Ночное время
}

print("Отправка запроса...")
resp = httpx.post(url, json=payload)
print(f"Ответ: {resp.status_code}")
print(resp.json())

print("\nЗамер производительности (100 запросов)...")
latencies = []
for _ in range(100):
    t0 = time.perf_counter()
    r = httpx.post(url, json=payload)
    latencies.append((time.perf_counter() - t0) * 1000)

print(f"Средняя задержка: {statistics.mean(latencies):.2f} мс")
print(f"p95: {statistics.quantiles(latencies, n=20)[18]:.2f} мс")
print(f"p99: {statistics.quantiles(latencies, n=100)[98]:.2f} мс")
print(f"Максимальная: {max(latencies):.2f} мс")
