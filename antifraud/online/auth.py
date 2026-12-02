import csv
from pathlib import Path
from dataclasses import dataclass, field
import hashlib
import hmac
import time
import secrets


@dataclass(frozen=True)
class ClientCredentials:
    username: str
    password: str = field(repr=False)
    hmac_secret: str = field(repr=False)


def load_credentials(path: Path) -> list[ClientCredentials]:
    # Проверяем существование файла
    if not path.is_file():
        raise FileNotFoundError("Credentials file not found")

    clients = []

    # Читаем TSV-файл
    with path.open("r", encoding="utf-8", newline="") as file:
        reader = csv.DictReader(file, delimiter="\t")

        required = {"username", "password", "hmac_secret"}

        if not required.issubset(reader.fieldnames or []):
            raise ValueError("Invalid credentials file format")

        # Создаём объект для каждого клиента
        for row in reader:
            client = ClientCredentials(
                username=row["username"],
                password=row["password"],
                hmac_secret=row["hmac_secret"]
            )

            clients.append(client)

    return clients

def sign_request(
    secret: str,
    method: str,
    path: str,
    body: bytes
) -> dict[str, str]:

    # Текущее время в секундах
    timestamp = str(int(time.time()))

    # Уникальный идентификатор запроса
    nonce = secrets.token_hex(16)

    # SHA-256 хеш тела запроса
    body_hash = hashlib.sha256(body).hexdigest()

    # Формируем строку для подписания
    canonical = "\n".join([
        timestamp,
        nonce,
        method.upper(),
        path,
        body_hash
    ])

    # Создаём HMAC-SHA256 подпись
    signature = hmac.new(
        secret.encode("utf-8"),
        canonical.encode("utf-8"),
        hashlib.sha256
    ).hexdigest()

    # Возвращаем заголовки для Java API
    return {
        "X-Timestamp": timestamp,
        "X-Nonce": nonce,
        "X-Signature": signature
    }