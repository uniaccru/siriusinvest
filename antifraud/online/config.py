from dataclasses import dataclass
from ipaddress import ip_address
from math import isfinite
from pathlib import Path
from urllib.parse import urlsplit

BANK_CREDENTIALS = Path.home() / ".siriusinvest/credentials/production_synthetic/credentials.tsv"
MOCK_CREDENTIALS = Path("data/online/mock-credentials.tsv")


def is_loopback(host: str) -> bool:
    if host.lower() == "localhost":
        return True
    try:
        return ip_address(host).is_loopback
    except ValueError:
        return False


@dataclass(frozen=True)
class OnlineConfig:
    base_url: str = "http://127.0.0.1:8080"
    credentials_path: Path = BANK_CREDENTIALS
    timeout: float = 10.0
    tps: int = 1
    duration: int = 10
    fraud_rate: float = 0.01
    mode: str = "bank"
    clients: int = 5
    workers: int = 20
    queue_size: int = 100
    connections: int = 25
    seed: int = 42
    output_dir: Path = Path("data/online")
    metrics_port: int = 0
    metrics_host: str = "127.0.0.1"
    log_level: str = "INFO"
    allow_test_host: bool = False
    bank_load_approved: bool = False
    docker_mock: bool = False
    shutdown_timeout: float = 30.0

    def __post_init__(self):
        if self.mode not in {"bank", "mock"}:
            raise ValueError("mode must be bank or mock")
        url = urlsplit(self.base_url)
        if (url.scheme not in {"http", "https"} or not url.hostname or url.username is not None
                or url.path not in {"", "/"} or url.query or url.fragment or url.port == 0):
            raise ValueError("base-url must be an HTTP(S) origin without credentials or path")
        internal_mock = (
            self.mode == "mock" and self.docker_mock and Path("/.dockerenv").is_file() and url.hostname == "mock"
        )
        authorized_bank = self.mode == "bank" and self.allow_test_host
        if not (is_loopback(url.hostname) or internal_mock or authorized_bank):
            raise ValueError("base-url must point to a local or explicitly authorized test environment")
        local_docker = url.hostname == "host.docker.internal"
        if authorized_bank and not (is_loopback(url.hostname) or local_docker) and url.scheme != "https":
            raise ValueError("non-local bank endpoints require HTTPS")
        limit = 50 if self.mode == "bank" else 100
        if not 1 <= self.tps <= limit:
            raise ValueError(f"{self.mode} RPS must be between 1 and {limit}")
        if self.mode == "bank" and self.tps > 10 and not self.bank_load_approved:
            raise ValueError("bank load above 10 RPS requires --bank-load-approved after test stand coordination")
        if self.duration < 0:
            raise ValueError("duration must be non-negative (0 runs until a signal)")
        for name, value, lower, upper in (
            ("clients", self.clients, 2, 5000),
            ("workers", self.workers, 1, 200),
            ("queue-size", self.queue_size, 1, 10000),
            ("connections", self.connections, 1, 200),
            ("metrics-port", self.metrics_port, 0, 65535),
            ("seed", self.seed, 0, 2**64 - 1),
        ):
            if not lower <= value <= upper:
                raise ValueError(f"{name} must be between {lower} and {upper}")
        if not 0 <= self.fraud_rate <= 1:
            raise ValueError("fraud-rate must be between 0 and 1")
        for value in (self.timeout, self.shutdown_timeout):
            if not isfinite(value) or not 0 < value <= 120:
                raise ValueError("timeouts must be positive and at most 120 seconds")
