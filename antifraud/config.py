"""Configuration for the local read-only synthetic-data environment."""
from dataclasses import dataclass, field
import os
from pathlib import Path
from typing import Mapping

from dotenv import dotenv_values

REPOSITORY_ROOT = Path(__file__).resolve().parent.parent
ALLOWED_DATABASE = "bank_ml_synthetic"


@dataclass(frozen=True)
class Settings:
    db_host: str
    db_port: int
    db_name: str
    db_user: str
    db_password: str = field(repr=False)

    @classmethod
    def load(cls, env: Mapping[str, str] | None = None, dotenv_path: Path | None = None) -> "Settings":
        """Existing process variables override the repository's existing .env."""
        path = dotenv_path if dotenv_path is not None else REPOSITORY_ROOT / ".env"
        values = {k: v for k, v in dotenv_values(path).items() if v is not None}
        values.update(dict(os.environ if env is None else env))
        name = values.get("DB_NAME", "")
        if name != ALLOWED_DATABASE:
            raise ValueError("DB_NAME must be exactly bank_ml_synthetic")
        password = values.get("DB_APP_PASSWORD", "")
        if not password:
            raise ValueError("DB_APP_PASSWORD is required")
        try:
            port = int(values.get("DB_PORT", "5432"))
        except ValueError:
            raise ValueError("DB_PORT must be an integer") from None
        if not 1 <= port <= 65535:
            raise ValueError("DB_PORT must be between 1 and 65535")
        return cls(values.get("DB_HOST", "localhost"), port, name,
                   values.get("DB_APP_USER", "bank_app"), password)
