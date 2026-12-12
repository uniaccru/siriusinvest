"""Synthetic regular income events, independent from fraud and account balances.

Amounts are in integer kopecks. Parameter ranges are assumptions for a synthetic
simulation, not measured banking statistics. The caller posts these events in the
same chronological ledger as customer payments and assigns their system source.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Mapping

import numpy as np

UTC = timezone.utc
DEFAULT_MONTHLY_RANGES = {
    'ordinary': (3_000_000, 10_000_000),
    'active': (5_000_000, 15_000_000),
    'infrequent': (1_500_000, 6_000_000),
    'large_transfers': (10_000_000, 35_000_000),
}


@dataclass(frozen=True)
class IncomeConfig:
    """All monetary ranges are inclusive monthly amounts in integer kopecks."""
    monthly_ranges_minor: Mapping[str, tuple[int, int]] = field(default_factory=lambda: dict(DEFAULT_MONTHLY_RANGES))
    enrolled_probability: float = 0.95
    monthly_payment_probability: float = 0.96
    max_day_jitter: int = 2
    max_variation_bps: int = 1000

    def validate(self) -> None:
        if set(self.monthly_ranges_minor) != set(DEFAULT_MONTHLY_RANGES):
            raise ValueError('income ranges must cover the four behavior profiles')
        for bounds in self.monthly_ranges_minor.values():
            if len(bounds) != 2 or any(isinstance(v, bool) or not isinstance(v, int) for v in bounds) or bounds[0] <= 0 or bounds[0] > bounds[1]:
                raise ValueError('income ranges must contain positive integer kopeck bounds')
        if not (0 <= self.enrolled_probability <= 1 and 0 <= self.monthly_payment_probability <= 1):
            raise ValueError('income probabilities must be in [0,1]')
        if not 0 <= self.max_day_jitter <= 27 or not 0 <= self.max_variation_bps <= 10000:
            raise ValueError('invalid income jitter or variation')


def _next_month(month: datetime) -> datetime:
    return month.replace(year=month.year + (month.month == 12), month=1 if month.month == 12 else month.month + 1)


def generate_income_events(customers: list[dict], accounts: list[dict], profiles: Mapping,
                           start: datetime, end: datetime, rng: np.random.Generator,
                           config: IncomeConfig | None = None) -> list[dict]:
    """Generate recurring salary, pension or external-income events in [start,end).

    Customers receive at most one recurring event each month, to one stable active
    RUB account. Enrollment, payment day and base amount are individual; monthly
    timing and amount vary. The calculation does not inspect balances or fraud.
    Customers without an eligible account are skipped.
    """
    config = config or IncomeConfig()
    config.validate()
    if start.tzinfo is None or end.tzinfo is None or start.utcoffset() != timedelta(0) or end.utcoffset() != timedelta(0) or start >= end:
        raise ValueError('income period must be a non-empty UTC interval')
    ids = [str(x['customer_id']) for x in customers]
    if len(set(ids)) != len(ids):
        raise ValueError('customer IDs must be unique')
    by_profile = {str(k): v for k, v in profiles.items()}
    by_owner: dict[str, list[dict]] = {}
    for account in accounts:
        if account['status'] == 'ACTIVE' and account['currency'] == 'RUB':
            by_owner.setdefault(str(account['customer_id']), []).append(account)
    for group in by_owner.values():
        group.sort(key=lambda a: str(a['account_id']))
    events: list[dict] = []
    for customer_id in sorted(ids):
        available = by_owner.get(customer_id, [])
        if not available:
            continue
        profile = by_profile.get(customer_id)
        if profile not in config.monthly_ranges_minor:
            raise ValueError('profile missing or invalid')
        if rng.random() >= config.enrolled_probability:
            continue
        account = available[int(rng.integers(len(available)))]
        created = account['account_created_at']
        if created.tzinfo is None or created.utcoffset() is None:
            raise ValueError('account creation time must be timezone aware')
        created = created.astimezone(UTC)
        low, high = config.monthly_ranges_minor[profile]
        baseline = int(rng.integers(low, high + 1))
        day = int(rng.integers(1, 29))
        # Types describe the source of a customer's recurring credit and do not
        # imply anything about that customer's or any transfer's fraud label.
        choice = rng.random()
        pension_probability = 0.45 if profile == 'infrequent' else 0.08
        income_type = 'pension' if choice < pension_probability else ('salary' if choice < 0.88 else 'external')
        month = start.astimezone(UTC).replace(day=1, hour=0, minute=0, second=0, microsecond=0)
        while month < end:
            if rng.random() < config.monthly_payment_probability:
                jitter = int(rng.integers(-config.max_day_jitter, config.max_day_jitter + 1))
                actual_day = max(1, min(28, day + jitter))
                when = month.replace(day=actual_day, hour=int(rng.integers(8, 20)),
                                     minute=int(rng.integers(60)), second=int(rng.integers(60)))
                variation = int(rng.integers(-config.max_variation_bps, config.max_variation_bps + 1))
                amount = max(low, min(high, baseline * (10000 + variation) // 10000))
                if start <= when < end and when >= created:
                    events.append({'timestamp': when, 'to_account_id': str(account['account_id']),
                                   'amount_minor': amount, 'income_type': income_type, 'currency': 'RUB'})
            month = _next_month(month)
    events.sort(key=lambda e: (e['timestamp'], e['to_account_id']))
    return events
