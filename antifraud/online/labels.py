import csv
from pathlib import Path
from datetime import datetime, timezone

from .scenarios import Transaction


class LabelStore:

    def __init__(
        self,
        path: Path = Path("data/online/labels.csv")
    ):
        self.path = path

        # Создаём папку для результатов
        self.path.parent.mkdir(
            parents=True,
            exist_ok=True
        )

        self.fields = [
            "transfer_id",
            "idempotency_key",
            "is_fraud",
            "scenario",
            "amount",
            "status",
            "recorded_at"
        ]

    def save(
        self,
        tx: Transaction,
        result: dict
    ):
        # Проверяем наличие заголовка
        write_header = (
            not self.path.exists()
            or self.path.stat().st_size == 0
        )

        with self.path.open(
            "a",
            encoding="utf-8",
            newline=""
        ) as file:

            writer = csv.DictWriter(
                file,
                fieldnames=self.fields
            )

            if write_header:
                writer.writeheader()

            # Сохраняем истинную метку
            writer.writerow({
                "transfer_id": result["id"],
                "idempotency_key": tx.idempotency_key,
                "is_fraud": int(tx.is_fraud),
                "scenario": tx.scenario,
                "amount": tx.amount,
                "status": result["status"],
                "recorded_at": datetime.now(
                    timezone.utc
                ).isoformat()
            })