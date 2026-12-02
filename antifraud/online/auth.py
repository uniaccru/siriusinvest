import csv
import hashlib
import hmac
import secrets
import time
from dataclasses import dataclass, field
from pathlib import Path


@dataclass(frozen=True)
class ClientCredentials:
    username: str
    password: str = field(repr=False)
    hmac_secret: str = field(repr=False)


def load_credentials(path: Path, *, limit: int = 5000) -> list[ClientCredentials]:
    # Проверяем существование файла
    if not path.is_file():
        raise FileNotFoundError("Credentials file not found")

    clients = []
    usernames = set()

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

            if (not all((client.username, client.password, client.hmac_secret))
                    or client.username in usernames):
                raise ValueError("empty or duplicate synthetic credentials")
            usernames.add(client.username)
            clients.append(client)
            if len(clients) > limit:
                raise ValueError("too many rows in synthetic credentials")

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
    canonical = f"{timestamp}\n{nonce}\n{method.upper()}\n{path}\n{body_hash}"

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