"""Latent settings for abstract synthetic fraud scenarios.

These are simulation controls, never model input columns or real fraud labels.
All controls are probabilistic; none is a deterministic fraud indicator.
Amounts are multipliers only: the caller performs monetary arithmetic in cents.
"""

from dataclasses import dataclass
from numbers import Integral

import numpy as np

SCENARIO_WEIGHTS: tuple[tuple[str, int], ...] = (
    ("account_takeover", 30),
    ("rapid_transfers", 20),
    ("unusual_amount", 20),
    ("new_payee_fraud", 15),
    ("money_mule", 15),
)


@dataclass(frozen=True, slots=True)
class FraudParameters:
    """Latent controls to mix into normal behavior for one synthetic event.

    ``burst`` only suggests a short interval; the caller must preserve global
    chronological ordering and must not guarantee a unique fraud feature.
    """

    amount_multiplier: float
    prefer_new_payee: bool
    hour_shift: int
    burst: bool


def scenario_counts(total: int) -> dict[str, int]:
    """Exact largest-remainder allocation; deterministic ties follow declaration order."""
    if isinstance(total, bool) or not isinstance(total, Integral) or total < 0:
        raise ValueError("total must be a non-negative integer")
    counts = [total * weight // 100 for _, weight in SCENARIO_WEIGHTS]
    rank = sorted(range(len(counts)), key=lambda i: (-(total * SCENARIO_WEIGHTS[i][1] % 100), i))
    for i in rank[:total - sum(counts)]:
        counts[i] += 1
    return {name: int(count) for (name, _), count in zip(SCENARIO_WEIGHTS, counts, strict=True)}


def draw_scenarios(total: int, rng: np.random.Generator) -> list[str]:
    """Randomly order exact scenario counts using the caller's seeded generator."""
    labels = [name for name, count in scenario_counts(total).items() for _ in range(count)]
    if labels:
        rng.shuffle(labels)
    return labels


# Parameters intentionally overlap between all groups and normal behavior.
# Tuples: log multiplier mean, new payee probability, shifted-hour probability,
# burst probability. Lognormal standard deviation is shared and fairly broad.
_CONTROLS = {
    "account_takeover": (0.12, 0.48, 0.50, 0.24),
    "rapid_transfers": (-0.10, 0.38, 0.22, 0.72),
    "unusual_amount": (0.48, 0.36, 0.20, 0.18),
    "new_payee_fraud": (0.08, 0.74, 0.25, 0.18),
    "money_mule": (0.18, 0.52, 0.25, 0.48),
}


def fraud_parameters(scenario: str, rng: np.random.Generator) -> FraudParameters:
    """Sample latent controls; the caller decides how to map them to events."""
    try:
        mean, new_probability, shift_probability, burst_probability = _CONTROLS[scenario]
    except KeyError:
        raise ValueError("unknown synthetic fraud scenario") from None
    # Non-zero probability of either outcome in every scenario. The multiplier
    # distribution has support over all positive values for every scenario.
    return FraudParameters(
        amount_multiplier=float(rng.lognormal(mean=mean, sigma=0.65)),
        prefer_new_payee=bool(rng.random() < new_probability),
        hour_shift=int(rng.choice([-5, -4, -3, 3, 4, 5])) if rng.random() < shift_probability else 0,
        burst=bool(rng.random() < burst_probability),
    )
