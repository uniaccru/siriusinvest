import asyncio
import csv
from pathlib import Path

FIELDS = (
    "run_id", "sequence", "transfer_id", "idempotency_key", "is_fraud", "scenario",
    "event_group", "amount", "planned_amount", "currency", "status", "scheduled_at", "sent_at",
    "response_at", "latency_ms", "queue_ms", "operation_ms", "http_status_code", "error_type",
    "reconciliation_status", "attempts",
)


class LabelStore:
    """One bounded writer. A scheduled sequence has exactly one terminal owner."""

    def __init__(self, directory: Path, queue_size=512):
        self.path = directory / "labels.csv"
        self.queue = asyncio.Queue(queue_size)
        self.written = 0

    async def save(self, row):
        await self.queue.put(row)

    async def close(self):
        await self.queue.put(None)

    async def run(self):
        with self.path.open("x", encoding="utf-8", newline="", buffering=128 * 1024) as output:
            writer = csv.DictWriter(output, fieldnames=FIELDS)
            writer.writeheader()
            while True:
                batch = []
                first = await self.queue.get()
                if first is None:
                    break
                batch.append(first)
                while len(batch) < 128 and not self.queue.empty():
                    row = self.queue.get_nowait()
                    if row is None:
                        await asyncio.to_thread(writer.writerows, batch)
                        self.written += len(batch)
                        return
                    batch.append(row)
                await asyncio.to_thread(writer.writerows, batch)
                self.written += len(batch)
