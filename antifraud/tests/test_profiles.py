from collections import Counter
from uuid import UUID

import pytest

from generators.profiles import PROFILE_WEIGHTS, assign_profiles


def customer_ids(n):
    return [UUID(int=i + 1) for i in range(n)]


def test_exact_distribution_for_5000_customers():
    result = assign_profiles(customer_ids(5000))
    assert len(result) == 5000
    assert Counter(result.values()) == {
        "ordinary": 2500,
        "active": 1250,
        "infrequent": 750,
        "large_transfers": 500,
    }


def test_seed_and_input_order_reproducibility():
    ids = customer_ids(100)
    first = assign_profiles(ids)
    assert first == assign_profiles(reversed(ids), seed=42)
    assert first == assign_profiles([str(value) for value in ids], seed=42)
    assert first != assign_profiles(ids, seed=43)


def test_small_samples_have_complete_valid_assignment():
    for n in range(101):
        result = assign_profiles(customer_ids(n))
        assert len(result) == n
        assert set(result.values()) <= {name for name, _ in PROFILE_WEIGHTS}
        counts = Counter(result.values())
        assert all(abs(counts[name] - n * weight / 100) < 1 for name, weight in PROFILE_WEIGHTS)


def test_duplicate_and_invalid_ids_are_rejected():
    customer_id = UUID(int=1)
    with pytest.raises(ValueError, match="distinct"):
        assign_profiles([customer_id, str(customer_id)])
    with pytest.raises(ValueError):
        assign_profiles(["not-a-uuid"])
