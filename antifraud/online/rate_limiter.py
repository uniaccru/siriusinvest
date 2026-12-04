import asyncio
import math
import time
from datetime import UTC, datetime
from email.utils import parsedate_to_datetime


class RequestLimiter:
    """Pace actual calls without accruing a burst allowance."""

    def __init__(self, rps):
        self.interval = 1 / rps if rps else 0
        self.next_at = 0.0
        self.paused_until = 0.0
        self.lock = asyncio.Lock()

    def defer(self, retry_after, fallback=1.0):
        delay = fallback
        if retry_after:
            try:
                delay = float(retry_after)
            except ValueError:
                try:
                    date = parsedate_to_datetime(retry_after)
                    delay = (date - datetime.now(UTC)).total_seconds()
                except (TypeError, ValueError, OverflowError):
                    delay = fallback
        if not math.isfinite(delay):
            delay = fallback
        self.paused_until = max(self.paused_until, time.monotonic() + max(0.05, delay))
        return self.paused_until - time.monotonic()

    async def acquire(self, max_wait=None):
        deadline = math.inf if max_wait is None else time.monotonic() + max_wait
        while True:
            async with self.lock:
                now = time.monotonic()
                remaining = max(self.next_at, self.paused_until) - now
                if remaining <= 0:
                    self.next_at = now + self.interval
                    return True
                if now + remaining > deadline:
                    return False
            await asyncio.sleep(remaining)


class Schedule:
    """Absolute monotonic slots, skipping expired slots on event loop stalls."""

    def __init__(self, rps, duration, started_at):
        self.interval = 1 / rps
        self.start = started_at
        self.total = duration * rps if duration else None
        self.index = 0

    @property
    def next_at(self):
        return self.start + self.index * self.interval

    def claim(self, now):
        latest = math.floor((now - self.start) / self.interval + 1e-8)
        if self.total is not None and latest >= self.total:
            missed = self.total - self.index
            self.index = self.total
            return missed, None
        if latest < self.index:
            return 0, None
        missed = latest - self.index
        self.index = latest + 1
        return missed, (latest, self.start + latest * self.interval)
