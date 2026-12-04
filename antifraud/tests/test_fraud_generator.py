from collections import Counter

import numpy as np
import pytest

from generators.fraud_generator import draw_scenarios, fraud_parameters, scenario_counts


def test_exact_allocation_for_target_volume():
    assert scenario_counts(5000) == {
        "account_takeover": 1500, "rapid_transfers": 1000, "unusual_amount": 1000,
        "new_payee_fraud": 750, "money_mule": 750,
    }


@pytest.mark.parametrize("count", range(0, 51))
def test_small_allocations_are_complete(count):
    counts = scenario_counts(count)
    assert sum(counts.values()) == count
    assert all(value >= 0 for value in counts.values())


@pytest.mark.parametrize("count", [-1, 1.5, True])
def test_invalid_counts(count):
    with pytest.raises(ValueError):
        scenario_counts(count)


def test_labels_and_parameters_are_reproducible():
    left, right = np.random.default_rng(42), np.random.default_rng(42)
    first, second = draw_scenarios(500, left), draw_scenarios(500, right)
    assert first == second
    assert Counter(first) == scenario_counts(500)
    assert [fraud_parameters(x, left) for x in first] == [fraud_parameters(x, right) for x in second]


def test_scenarios_overlap_and_neither_flag_is_deterministic():
    rng = np.random.default_rng(42)
    for name in scenario_counts(500):
        samples = [fraud_parameters(name, rng) for _ in range(500)]
        assert any(p.prefer_new_payee for p in samples)
        assert any(not p.prefer_new_payee for p in samples)
        assert any(p.burst for p in samples) and any(not p.burst for p in samples)
        assert any(p.hour_shift == 0 for p in samples) and any(p.hour_shift != 0 for p in samples)
        assert any(p.amount_multiplier < 1 for p in samples)
        assert any(p.amount_multiplier > 1 for p in samples)


def test_unknown_scenario():
    with pytest.raises(ValueError):
        fraud_parameters("unknown", np.random.default_rng(42))
