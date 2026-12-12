import asyncio
import logging
import time
from dataclasses import dataclass, replace
from datetime import UTC, datetime, timedelta
from uuid import UUID

import httpx

from .async_api_client import Cooldown, InvalidResponse, error_code, parse_json
from .metrics import STATUSES
from .money import format_minor, to_minor
from .rate_limiter import Schedule
from .scenarios import Transaction

logger = logging.getLogger(__name__)


def utc_now():
    return datetime.now(UTC).isoformat()


@dataclass(slots=True)
class Work:
    tx: Transaction
    scheduled: float
    scheduled_at: str
    wait_for: asyncio.Event | None = None
    notify: asyncio.Event | None = None


@dataclass(slots=True)
class Outcome:
    status: str
    transfer_id: str | None = None
    error: str | None = None
    reconciliation: str = "not_required"
    unresolved: bool = False


class Attempt:
    def __init__(self, metrics):
        self.metrics = metrics
        self.count = 0
        self.started = None
        self.sent_at = None
        self.response_at = None
        self.status = None
        self.latency = None
        self.possible_commit = False
        self.transfer_id = None

    def sent(self):
        self.count += 1
        self.metrics.counters["attempted"] += 1
        if self.count > 1:
            self.metrics.counters["retries"] += 1
        self.started = time.monotonic()
        if self.sent_at is None:
            self.sent_at = utc_now()
        self.status = self.response_at = self.latency = None
        self.possible_commit = True

    def received(self, status_code):
        self.response_at = utc_now()
        self.status = status_code
        self.finished()
        self.metrics.latencies["http"].observe(self.latency)
        self.metrics.counters["responses"] += 1
        self.metrics.http_statuses[status_code] += 1
        if status_code >= 400:
            self.metrics.counters["http_errors"] += 1
        if status_code == 429:
            self.metrics.counters["rate_limit_errors"] += 1

    def finished(self):
        if self.started is not None:
            self.latency = (time.monotonic() - self.started) * 1000


class TransactionGenerator:
    def __init__(self, config, api, cache, pool, scenario, labels, metrics, run_id):
        self.config = config
        self.api = api
        self.cache = cache
        self.pool = pool
        self.scenario = scenario
        self.labels = labels
        self.metrics = metrics
        self.run_id = run_id
        self.queue = asyncio.Queue(config.queue_size)
        self.stopping_workers = False

    def key(self, work):
        return f"{self.run_id}-{work.tx.index:x}"

    async def produce(self, stop):
        clock = Schedule(self.config.tps, self.config.duration, self.metrics.started)
        utc_start = datetime.now(UTC)
        link = None
        while not stop.is_set() and (clock.total is None or clock.index < clock.total):
            delay = clock.next_at - time.monotonic()
            if delay > 0:
                try:
                    await asyncio.wait_for(stop.wait(), delay)
                except TimeoutError:
                    pass
                if stop.is_set():
                    break
            missed, claimed = clock.claim(time.monotonic())
            self.metrics.counters["missed_slots"] += missed
            if claimed is None:
                continue
            index, at = claimed
            tx = self.scenario.next(index)
            work = Work(tx, at, (utc_start + timedelta(seconds=at - clock.start)).isoformat())
            if tx.event_group == index:
                link = work.notify = asyncio.Event()
            elif tx.event_group is not None:
                work.wait_for = link
            counts = self.metrics.counters
            counts["scheduled"] += 1
            counts["fraud" if tx.is_fraud else "normal"] += 1
            try:
                self.queue.put_nowait(work)
            except asyncio.QueueFull:
                await self.record(work, Outcome("DROPPED", error="queue_full"))
                if work.notify:
                    work.notify.set()
            else:
                self.metrics.queue_depth(self.queue.qsize())
        if self.config.duration and not stop.is_set():
            delay = max(0, clock.start + self.config.duration - time.monotonic())
            try:
                await asyncio.wait_for(stop.wait(), delay)
            except TimeoutError:
                pass

    @staticmethod
    def view_id(data):
        try:
            return str(UUID(data["id"]))
        except (KeyError, ValueError, TypeError, AttributeError):
            return None

    @classmethod
    def view(cls, data, tx, amount):
        try:
            transfer_id = cls.view_id(data)
            if (not transfer_id or data["status"] not in STATUSES or data["fromAccount"] != tx.from_account
                    or data["toAccount"] != tx.to_account or data["currency"] != "RUB"
                    or to_minor(data["amount"]) != amount):
                raise ValueError
            return transfer_id, data["status"]
        except (KeyError, TypeError, ValueError):
            raise InvalidResponse("invalid transfer response") from None

    async def reconcile(self, work, amount, attempt, token, reason):
        try:
            data = await self.api.get_transfer(
                token, transfer_id=attempt.transfer_id, key=self.key(work),
            )
            if data is not None:
                transfer_id, status = self.view(data, work.tx, amount)
                if (not attempt.transfer_id or transfer_id == attempt.transfer_id) and status != "CREATED":
                    self.metrics.counters["reconciled"] += 1
                    return Outcome(status, transfer_id, reason, "resolved")
        except (httpx.HTTPError, Cooldown, InvalidResponse):
            pass
        status = "CREATED" if reason == "created_pending" else "UNRESOLVED"
        return Outcome(status, attempt.transfer_id, reason, "unresolved", unresolved=True)

    async def submit(self, work, amount, attempt, credentials, token):
        tx = work.tx
        body = self.api.transfer_body(tx.from_account, tx.to_account, amount, "RUB")
        try:
            response = await self.api.post_transfer(credentials, token, body, self.key(work), attempt)
            if response.status_code == 429 and error_code(response) == "RATE_LIMITED":
                # These specific mock/Java responses are generated before admission.
                attempt.possible_commit = False
                response = await self.api.post_transfer(credentials, token, body, self.key(work), attempt)
            status = response.status_code
            if status in {200, 201}:
                data = parse_json(response)
                transfer_id, outcome = self.view(data, tx, amount)
                attempt.transfer_id = transfer_id
                if outcome != "CREATED":
                    return Outcome(outcome, transfer_id)
                reason = "created_pending"
            else:
                code = error_code(response)
                if status == 401 and "invalid_token" in response.headers.get("WWW-Authenticate", ""):
                    self.cache.invalidate(credentials.username, token)
                if status in {400, 401, 403, 404, 405, 413, 415, 422} or (
                    status == 429 and code == "RATE_LIMITED"
                ):
                    attempt.possible_commit = False
                    return Outcome("HTTP_ERROR", error=f"http_{status}")
                # A non-contract response may follow a commit. Use only a validated UUID for lookup.
                if status >= 500:
                    try:
                        attempt.transfer_id = self.view_id(parse_json(response))
                    except InvalidResponse:
                        pass
                reason = f"http_{status}"
        except Cooldown:
            return Outcome("HTTP_ERROR", error="rate_limit_cooldown")
        except httpx.TimeoutException as exc:
            self.metrics.counters["timeouts"] += 1
            attempt.finished()
            if isinstance(exc, (httpx.ConnectTimeout, httpx.PoolTimeout)):
                attempt.possible_commit = False
            reason = "timeout"
        except httpx.RequestError as exc:
            self.metrics.counters["transport_errors"] += 1
            attempt.finished()
            if isinstance(exc, httpx.ConnectError):
                attempt.possible_commit = False
            reason = "transport_error"
        except InvalidResponse:
            reason = "invalid_response"
        if attempt.possible_commit:
            return await self.reconcile(work, amount, attempt, token, reason)
        return Outcome("HTTP_ERROR", error=reason)

    async def record(self, work, result, attempt=None, amount=None, queue_ms=None):
        tx = work.tx
        operation_ms = max(0.0, (time.monotonic() - work.scheduled) * 1000)
        row = {
            "run_id": self.run_id, "sequence": tx.index, "transfer_id": result.transfer_id,
            "idempotency_key": self.key(work), "is_fraud": int(tx.is_fraud),
            "scenario": tx.scenario, "event_group": tx.event_group,
            "amount": format_minor(amount) if amount else None,
            "planned_amount": format_minor(tx.amount_minor), "currency": "RUB", "status": result.status,
            "scheduled_at": work.scheduled_at, "sent_at": attempt.sent_at if attempt else None,
            "response_at": attempt.response_at if attempt else None,
            "latency_ms": attempt.latency if attempt else None, "queue_ms": queue_ms,
            "operation_ms": operation_ms, "http_status_code": attempt.status if attempt else None,
            "error_type": result.error, "reconciliation_status": result.reconciliation,
            "attempts": attempt.count if attempt else 0,
        }
        try:
            await self.labels.save(row)
        except asyncio.CancelledError:
            if not self.stopping_workers:
                raise
            # Queue.put is only cancellable while waiting for capacity, before insertion.
            await self.labels.save(row)
            self.count_result(result, operation_ms)
            raise
        self.count_result(result, operation_ms)

    def count_result(self, result, operation_ms):
        self.metrics.latencies["operation"].observe(operation_ms)
        counts = self.metrics.counters
        if result.status in STATUSES:
            self.metrics.statuses[result.status] += 1
            if not result.unresolved:
                counts["successful"] += 1
        if result.status == "DROPPED":
            counts["dropped"] += 1
        elif result.error:
            counts["technical_errors"] += 1
        if result.unresolved:
            counts["unresolved"] += 1

    async def process(self, work):
        tx = work.tx
        queue_ms = max(0.0, (time.monotonic() - work.scheduled) * 1000)
        self.metrics.latencies["queue"].observe(queue_ms)
        attempt = Attempt(self.metrics)
        amount = None
        cancelled = False
        try:
            if work.wait_for:
                await work.wait_for.wait()
            if not tx.is_fraud and not self.pool.transfer_limit(tx.from_account):
                sender, recipient = self.pool.alternate_route(tx.from_account, tx.to_account)
                work.tx = tx = replace(tx, from_account=sender, to_account=recipient)
            maximum = min(tx.amount_minor, self.pool.transfer_limit(tx.from_account))
            if self.pool.reserve(tx.from_account, maximum):
                amount = maximum
                credentials = self.pool.accounts[tx.from_account].credentials
                token = await self.cache.get_token(credentials)
                result = await self.submit(work, amount, attempt, credentials, token)
            else:
                reason = "quarantined" if self.pool.accounts[tx.from_account].quarantined else "local_insufficient_funds"
                result = Outcome("DROPPED", error=reason)
        except asyncio.CancelledError:
            if not self.stopping_workers:
                raise
            cancelled = True
            unresolved = attempt.possible_commit
            result = Outcome("UNRESOLVED" if unresolved else "DROPPED", attempt.transfer_id,
                             "shutdown", "unresolved" if unresolved else "not_required", unresolved)
        except (httpx.HTTPError, Cooldown, InvalidResponse):
            # Login failed before the POST. Keep the error class low-cardinality.
            result = Outcome("HTTP_ERROR", error="authentication")
        if amount is not None:
            self.pool.settle(
                tx.from_account, tx.to_account, amount, completed=result.status == "COMPLETED",
                unresolved=result.unresolved,
            )
        await self.record(work, result, attempt, amount, queue_ms)
        if cancelled:
            raise asyncio.CancelledError

    async def worker(self):
        while True:
            work = await self.queue.get()
            self.metrics.queue_depth(self.queue.qsize())
            self.metrics.worker_change(1)
            try:
                await self.process(work)
            finally:
                if work.notify:
                    work.notify.set()
                self.queue.task_done()
                self.metrics.worker_change(-1)

    async def monitor(self):
        previous = 0
        logged_at = time.monotonic()
        while True:
            await asyncio.sleep(1)
            self.metrics.sample_resources()
            now = time.monotonic()
            if now - logged_at >= 10:
                count = self.metrics.counters["attempted"]
                logger.info("Attempts %.1f RPS (last %.1f s), completed %d, backlog %d, drops %d",
                             (count - previous) / (now - logged_at), now - logged_at,
                             self.metrics.statuses["COMPLETED"], self.metrics.backlog,
                             self.metrics.counters["dropped"])
                previous, logged_at = count, now

    async def run(self, stop):
        self.metrics.started = time.monotonic()
        self.metrics.sample_resources()
        async with asyncio.TaskGroup() as group:
            group.create_task(self.labels.run())
            monitor = group.create_task(self.monitor())
            workers = [group.create_task(self.worker()) for _ in range(self.config.workers)]
            await self.produce(stop)
            self.metrics.active_seconds = time.monotonic() - self.metrics.started
            try:
                await asyncio.wait_for(self.queue.join(), self.config.shutdown_timeout)
            except TimeoutError:
                logger.warning("Drain timeout reached, recording remaining operations")
            self.stopping_workers = True
            for worker in workers:
                worker.cancel()
            await asyncio.gather(*workers, return_exceptions=True)
            while not self.queue.empty():
                work = self.queue.get_nowait()
                self.queue.task_done()
                await self.record(work, Outcome("DROPPED", error="shutdown"))
            self.metrics.queue_depth(0)
            monitor.cancel()
            await self.labels.close()
        self.metrics.elapsed_seconds = time.monotonic() - self.metrics.started
        self.metrics.sample_resources()
