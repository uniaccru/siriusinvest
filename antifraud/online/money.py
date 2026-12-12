from decimal import Decimal, InvalidOperation

MAX_MINOR = 99_999_999_999_999_999


def to_minor(value, *, allow_zero=False):
    """Parse Java BigDecimal money exactly, allowing at most two meaningful decimals."""
    if isinstance(value, bool):
        raise ValueError("invalid amount")
    try:
        amount = Decimal(str(value))
        if not amount.is_finite() or not (0 if allow_zero else Decimal("0.01")) <= amount <= Decimal(MAX_MINOR) / 100:
            raise ValueError("amount out of range")
        minor = amount * 100
        if minor != minor.to_integral_value():
            raise ValueError("amount must have at most two decimal places")
        return int(minor)
    except (InvalidOperation, TypeError):
        raise ValueError("invalid amount") from None


def format_minor(amount):
    if type(amount) is not int or not 1 <= amount <= MAX_MINOR:
        raise ValueError("invalid minor-unit transaction amount")
    major, minor = divmod(amount, 100)
    return f"{major}.{minor:02d}"
