"""Reproducible normal-transaction sampling primitives; money is integer kopecks."""
from collections.abc import Sequence
from datetime import datetime, timedelta, timezone
from typing import TypeVar
import numpy as np

PROFILE_ACTIVITY = {"ordinary": 1., "active": 2.8, "infrequent": .3, "large_transfers": .8}
PROFILE_MEDIAN_MINOR = {"ordinary": 100_000, "active": 75_000, "infrequent": 130_000, "large_transfers": 400_000}
T = TypeVar("T")
_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


def activity_weights(profiles: Sequence[str], rng: np.random.Generator | None = None) -> np.ndarray:
    """Per-customer relative weights with optional individual heterogeneity."""
    try:
        weights = np.array([PROFILE_ACTIVITY[p] for p in profiles], dtype=np.float64)
    except KeyError as exc:
        raise ValueError(f"unknown profile: {exc.args[0]}") from None
    if rng is not None:
        weights *= rng.lognormal(0., .45, size=len(weights))
    return weights


def sample_amount_minor(profile: str, rng: np.random.Generator) -> int:
    """Positive, heavy-tailed minor-unit amount; profiles share overlapping support."""
    if profile not in PROFILE_MEDIAN_MINOR:
        raise ValueError(f"unknown profile: {profile}")
    amount = rng.lognormal(np.log(PROFILE_MEDIAN_MINOR[profile]), 1.)
    if rng.random() < .07:
        amount *= rng.lognormal(0., .8)
    return max(1, min(round(float(amount)), 99_999_999_999_999_999))


def _bounds(start: datetime, end: datetime) -> tuple[datetime, int]:
    if start.tzinfo is None or start.utcoffset() is None or end.tzinfo is None or end.utcoffset() is None:
        raise ValueError("start and end must be timezone-aware")
    start, end = start.astimezone(timezone.utc), end.astimezone(timezone.utc)
    delta = end - start
    micros = (delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds
    if micros <= 0:
        raise ValueError("end must be after start")
    return start, micros


def sample_time(start: datetime, end: datetime, profile: str, rng: np.random.Generator) -> datetime:
    """UTC date inside [start, end), with hour-of-day and weekday modulation."""
    if profile not in PROFILE_ACTIVITY:
        raise ValueError(f"unknown profile: {profile}")
    start, micros = _bounds(start, end)
    while True:
        value = start + timedelta(microseconds=int(rng.integers(micros)))
        hour_factor = 1. if 8 <= value.hour < 22 else .32
        if profile == "active" and 18 <= value.hour < 23:
            hour_factor = 1.
        if rng.random() < hour_factor * (.78 if value.weekday() >= 5 else 1.):
            return value


def sample_times(start: datetime, end: datetime, profiles: Sequence[str], rng: np.random.Generator) -> list[datetime]:
    """Vectorised draws aligned with profiles, each in the half-open UTC window."""
    start, micros = _bounds(start, end)
    profiles_array = np.asarray(profiles, dtype=str)
    if set(profiles_array.tolist()) - PROFILE_ACTIVITY.keys():
        raise ValueError("unknown profile")
    result = np.empty(len(profiles_array), dtype=np.int64)
    pending = np.arange(len(result))
    delta = start - _EPOCH
    start_us = (delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds
    while len(pending):
        candidates = rng.integers(0, micros, size=len(pending), dtype=np.int64)
        seconds = (start_us + candidates) // 1_000_000
        hour = (seconds // 3600) % 24
        weekday = (seconds // 86400 + 3) % 7
        hourly = np.where((hour >= 8) & (hour < 22), 1., .32)
        hourly = np.where((profiles_array[pending] == "active") & (hour >= 18) & (hour < 23), 1., hourly)
        accepted = rng.random(len(pending)) < hourly * np.where(weekday >= 5, .78, 1.)
        result[pending[accepted]] = candidates[accepted]
        pending = pending[~accepted]
    return [start + timedelta(microseconds=int(value)) for value in result]


def choose_recipient(rng: np.random.Generator, sender_id: T, eligible_ids: Sequence[T], known_payees: Sequence[T]) -> T:
    """Choose an eligible recipient, preferring prior payees while allowing new ones."""
    eligible = [value for value in eligible_ids if value != sender_id]
    if not eligible:
        raise ValueError("at least one different eligible recipient is required")
    eligible_set = set(eligible)
    known = list(dict.fromkeys(value for value in known_payees if value in eligible_set))
    known_set = set(known)
    new = [value for value in eligible if value not in known_set]
    pool = known if known and (not new or rng.random() < .75) else new or eligible
    return pool[int(rng.integers(len(pool)))]
