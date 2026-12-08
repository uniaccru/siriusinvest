"""Deterministic synthetic customer profile assignment.

Profiles are assigned to customers, not accounts. Their exact counts use the
largest-remainder method, so the 50/25/15/10 split is exact for 5,000 users.
Assignments depend only on the customer UUID set and seed, not input order.
This module contains no banking credentials and never accesses PostgreSQL.
"""

from collections.abc import Iterable
from random import Random
from uuid import UUID

PROFILE_WEIGHTS: tuple[tuple[str, int], ...] = (
    ("ordinary", 50),
    ("active", 25),
    ("infrequent", 15),
    ("large_transfers", 10),
)


def assign_profiles(customer_ids: Iterable[UUID | str], seed: int = 42) -> dict[UUID, str]:
    """Assign a profile once per distinct UUID, in reproducible proportions.

    UUIDs are sorted before shuffling so account/SQL result ordering does not
    affect the assignment. Invalid or duplicate UUIDs raise ValueError rather
    than silently giving one customer multiple profiles. Adding or removing a
    customer may change other assignments, so persist the resulting mapping
    alongside the dataset for future use.
    """
    ids = [value if isinstance(value, UUID) else UUID(str(value)) for value in customer_ids]
    if len(set(ids)) != len(ids):
        raise ValueError("customer_ids must contain distinct UUIDs")
    ids.sort(key=lambda value: value.int)
    Random(seed).shuffle(ids)

    count = len(ids)
    sizes = [count * weight // 100 for _, weight in PROFILE_WEIGHTS]
    remainder_order = sorted(
        range(len(PROFILE_WEIGHTS)),
        key=lambda i: (-(count * PROFILE_WEIGHTS[i][1] % 100), i),
    )
    for i in remainder_order[:count - sum(sizes)]:
        sizes[i] += 1

    result: dict[UUID, str] = {}
    offset = 0
    for (profile, _), size in zip(PROFILE_WEIGHTS, sizes, strict=True):
        for customer_id in ids[offset:offset + size]:
            result[customer_id] = profile
        offset += size
    return result
