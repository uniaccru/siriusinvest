from pathlib import Path
from dataclasses import dataclass


@dataclass(frozen=True)
class OnlineConfig:

    # Адрес локального банковского API
    base_url: str = "http://127.0.0.1:8080"

    # Путь к учётным данным синтетических клиентов
    credentials_path: Path = (
        Path.home()
        / ".siriusinvest"
        / "credentials"
        / "production_synthetic"
        / "credentials.tsv"
    )

    # Тайм-аут HTTP-запроса
    timeout: float = 10.0

    # Транзакций в секунду
    tps: int = 1

    # Продолжительность симуляции в секундах
    duration: int = 60

    # Доля мошеннических транзакций (1%)
    fraud_rate: float = 0.01