from datetime import datetime, timezone
import numpy as np
import pytest
from generators.normal_generator import activity_weights, choose_recipient, sample_amount_minor, sample_time, sample_times

START = datetime(2026, 9, 1, tzinfo=timezone.utc)
END = datetime(2026, 11, 30, tzinfo=timezone.utc)


def test_amounts_are_positive_integer_and_reproducible():
    a = [sample_amount_minor("ordinary", np.random.default_rng(i)) for i in range(500)]
    b = [sample_amount_minor("ordinary", np.random.default_rng(i)) for i in range(500)]
    assert a == b and all(type(v) is int and v > 0 for v in a)
    assert max(a) > 5 * sorted(a)[len(a)//2]


def test_times_in_window_and_reproducible_and_nights_possible():
    profiles = ["ordinary", "active", "infrequent", "large_transfers"] * 500
    first = sample_times(START, END, profiles, np.random.default_rng(42))
    assert first == sample_times(START, END, profiles, np.random.default_rng(42))
    assert all(START <= t < END and t.utcoffset().total_seconds() == 0 for t in first)
    assert any(t.hour < 6 for t in first)
    assert any(t.weekday() >= 5 for t in first)
    assert START <= sample_time(START, END, "ordinary", np.random.default_rng(3)) < END


def test_profile_activity_and_known_payees():
    weights = activity_weights(["ordinary", "active", "infrequent", "large_transfers"])
    assert weights[1] > weights[0] > weights[2] > 0
    assert np.array_equal(activity_weights(["ordinary"] * 5, np.random.default_rng(42)), activity_weights(["ordinary"] * 5, np.random.default_rng(42)))
    rng = np.random.default_rng(42)
    selected = [choose_recipient(rng, 1, [1, 2, 3], [2]) for _ in range(1000)]
    assert 500 < selected.count(2) < 950 and set(selected) == {2, 3}
    with pytest.raises(ValueError):
        choose_recipient(rng, 1, [1], [])


def test_invalid_inputs_rejected():
    with pytest.raises(ValueError):
        sample_time(START.replace(tzinfo=None), END, "ordinary", np.random.default_rng(1))
    with pytest.raises(ValueError):
        sample_amount_minor("unrecognised", np.random.default_rng(1))
