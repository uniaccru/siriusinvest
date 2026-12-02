import random
import uuid

from dataclasses import dataclass, field


@dataclass(frozen=True)
class Transaction:

    # Счета отправителя и получателя
    from_account: str
    to_account: str

    # Параметры перевода
    amount: int
    currency: str = "RUB"

    # Истинная метка операции
    is_fraud: bool = False
    scenario: str = "normal"

    # Уникальный идентификатор операции
    idempotency_key: str = field(
        default_factory=lambda: str(uuid.uuid4())
    )


def generate_normal_transaction(
    from_account: str,
    to_account: str,
    balance: float
) -> Transaction:

    # Проверяем, что счета различаются
    if from_account == to_account:
        raise ValueError("Accounts must be different")

    # Ограничиваем сумму доступным балансом
    max_amount = min(5000, int(balance))

    if max_amount < 100:
        raise ValueError("Insufficient balance")

    # Генерируем сумму обычного перевода
    amount = random.randint(100, max_amount)

    return Transaction(
        from_account=from_account,
        to_account=to_account,
        amount=amount
    )

def generate_fraud_transaction(
    from_account: str,
    to_account: str,
    balance: float
) -> Transaction:

    if from_account == to_account:
        raise ValueError("Accounts must be different")

    max_amount = min(50000, int(balance))

    if max_amount < 10000:
        raise ValueError("Insufficient test balance")

    amount = random.randint(10000, max_amount)

    return Transaction(
        from_account=from_account,
        to_account=to_account,
        amount=amount,
        is_fraud=True,
        scenario="unusual_amount"
    )

def generate_transaction(
    from_account: str,
    to_account: str,
    balance: float,
    fraud_rate: float = 0.01
) -> Transaction:

    # Проверяем корректность вероятности
    if not 0 <= fraud_rate <= 1:
        raise ValueError("Invalid fraud rate")

    # Выбираем тип транзакции
    if random.random() < fraud_rate:
        return generate_fraud_transaction(
            from_account=from_account,
            to_account=to_account,
            balance=balance
        )

    return generate_normal_transaction(
        from_account=from_account,
        to_account=to_account,
        balance=balance
    )