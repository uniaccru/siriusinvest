import bisect
import math
import time
from collections import Counter

import psutil
from prometheus_client import CollectorRegistry, start_http_server
from prometheus_client.core import (
    CounterMetricFamily,
    GaugeMetricFamily,
    HistogramMetricFamily,
)

STATUSES = ("COMPLETED", "CHALLENGED", "REJECTED", "FAILED", "EXPIRED", "CREATED")
COUNTERS = (
    "scheduled", "missed_slots", "attempted", "responses", "successful", "dropped",
    "http_errors", "timeouts", "rate_limit_errors", "transport_errors", "technical_errors",
    "unresolved", "normal", "fraud", "retries", "reconciled",
)
BUCKETS_MS = tuple(0.01 * 1.05**i for i in range(390))


class Latency:
    def __init__(self):
        self.buckets = [0] * (len(BUCKETS_MS) + 1)
        self.count = 0
        self.total = 0.0
        self.minimum = math.inf
        self.maximum = 0.0

    def observe(self, ms):
        self.buckets[bisect.bisect_left(BUCKETS_MS, ms)] += 1
        self.count += 1
        self.total += ms
        self.minimum = min(self.minimum, ms)
        self.maximum = max(self.maximum, ms)

    def percentile(self, fraction):
        if not self.count:
            return None
        rank = math.ceil(self.count * fraction)
        for index, n in enumerate(self.buckets):
            rank -= n
            if rank <= 0:
                bound = BUCKETS_MS[index] if index < len(BUCKETS_MS) else self.maximum
                return min(self.maximum, max(self.minimum, bound))

    def report(self):
        return {
            "count": self.count,
            "mean": self.total / self.count if self.count else None,
            "min": self.minimum if self.count else None,
            "max": self.maximum if self.count else None,
            **{name: self.percentile(p) for name, p in (("p50", .50), ("p95", .95), ("p99", .99))},
        }


class MetricsCollector:
    def __init__(self, rps):
        self.target = rps
        self.counters = Counter(dict.fromkeys(COUNTERS, 0))
        self.statuses = Counter(dict.fromkeys(STATUSES, 0))
        self.http_statuses = Counter()
        self.latencies = {name: Latency() for name in ("http", "queue", "operation")}
        self.backlog = self.max_backlog = self.active_workers = self.peak_workers = 0
        self.started = self.active_seconds = self.elapsed_seconds = 0.0
        self.cache = None
        self.process = psutil.Process()
        self.cpu_start = self.cpu_seconds()
        self.rss_start = self.rss_final = self.rss_peak = self.process.memory_info().rss
        self.exporter = None

    def cpu_seconds(self):
        usage = self.process.cpu_times()
        return usage.user + usage.system

    def sample_resources(self):
        self.rss_final = self.process.memory_info().rss
        self.rss_peak = max(self.rss_peak, self.rss_final)

    def queue_depth(self, size):
        self.backlog = size
        self.max_backlog = max(self.max_backlog, size)

    def worker_change(self, delta):
        self.active_workers += delta
        self.peak_workers = max(self.peak_workers, self.active_workers)

    def report(self):
        elapsed = max(self.elapsed_seconds or (time.monotonic() - self.started if self.started else 0), 0)
        active = self.active_seconds or elapsed
        rates = {"target": self.target}
        for name in ("scheduled", "attempted", "responses", "successful"):
            rates[name] = self.counters[name] / max(active if name == "scheduled" else elapsed, 1e-9)
        rates["completed"] = self.statuses["COMPLETED"] / max(elapsed, 1e-9)
        return {
            "active_seconds": active,
            "elapsed_seconds": elapsed,
            "counts": dict(self.counters),
            "statuses": dict(self.statuses),
            "http_statuses": dict(sorted(self.http_statuses.items())),
            "rps": rates,
            "latency_ms": {name: latency.report() for name, latency in self.latencies.items()},
            "fraud_fraction": self.counters["fraud"] / max(1, self.counters["scheduled"]),
            "queue": {"backlog": self.backlog, "peak": self.max_backlog},
            "workers": {"active": self.active_workers, "peak": self.peak_workers},
            "jwt_cache": self.cache.report() if self.cache else {},
            "resources": {
                "rss_start_bytes": self.rss_start, "rss_end_bytes": self.rss_final,
                "rss_peak_sample_bytes": self.rss_peak,
                "cpu_avg_percent_one_core": (self.cpu_seconds() - self.cpu_start) * 100 / max(elapsed, 1e-9),
            },
        }

    def start_exporter(self, port, host):
        if port:
            registry = CollectorRegistry(auto_describe=False)
            registry.register(self)
            self.exporter = start_http_server(port, addr=host, registry=registry)

    def close_exporter(self):
        if self.exporter:
            server, thread = self.exporter
            server.shutdown()
            server.server_close()
            thread.join()

    def collect(self):
        # The HTTP exporter scrapes from a thread. Copy bounded containers before iterating.
        counters = CounterMetricFamily("online_operations", "Run counters by kind", labels=["kind"])
        for name, value in self.counters.copy().items():
            counters.add_metric([name], value)
        yield counters
        statuses = CounterMetricFamily("online_transfer_status", "Observed transfer status", labels=["status"])
        for name, value in self.statuses.copy().items():
            statuses.add_metric([name], value)
        yield statuses
        if self.cache:
            cache = CounterMetricFamily("online_jwt_cache", "JWT cache events", labels=["kind"])
            for name, count in self.cache.report().items():
                cache.add_metric([name], count)
            yield cache
        for name, value in (
            ("target_rps", self.target), ("queue_backlog", self.backlog),
            ("queue_peak", self.max_backlog), ("active_workers", self.active_workers),
            ("process_resident_memory_bytes", self.rss_final),
        ):
            yield GaugeMetricFamily(f"online_{name}", "Online generator " + name, value=value)
        yield CounterMetricFamily("online_process_cpu_seconds", "Process CPU seconds", value=self.cpu_seconds())
        hist = HistogramMetricFamily("online_latency_seconds", "Transfer timing distributions", labels=["stage"])
        for name, latency in self.latencies.items():
            n = 0
            buckets = []
            for bound, count in zip(BUCKETS_MS, latency.buckets):
                n += count
                buckets.append((str(bound / 1000), n))
            buckets.append(("+Inf", n + latency.buckets[-1]))
            hist.add_metric([name], buckets, latency.total / 1000)
        yield hist
