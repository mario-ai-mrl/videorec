#!/usr/bin/env python3
"""Reproducible HTTP benchmark for the VideoRec recommendation endpoint.

Standard library only (Python 3.9+). It drives the real Spring Boot process over HTTP,
so Tomcat, the recall/rank/rerank pipeline and the synchronous H2 rec_log insert are all
inside the measured path.

Two modes:
  * fixed rate (``--rate 1000``): each worker takes the next absolute schedule slot,
    sleeps until it is due, then sends. This is an open-loop target-rate attempt: if the
    service cannot keep up, achieved QPS falls below the target instead of the script
    silently slowing down. Latency is measured from when the request is actually sent.
  * closed loop (``--rate 0``): each worker sends the next request as soon as the previous
    response arrives. This measures maximum throughput at ``--concurrency``.

Example (from videorec/):
  python scripts/benchmark.py --base-url http://127.0.0.1:8080 --rate 1000 \
      --concurrency 64 --duration 30 --warmup 8 --target-qps 1000 --target-p99-ms 150 \
      --output ../videorec-benchmark.json

Exit code is 0 when the run completed (even if the SLO was missed); --strict exits 1 on
request errors or a missed target so CI can gate on it explicitly.
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
import platform
import random
import statistics
import sys
import threading
import time
from collections import Counter
from urllib.parse import urlparse


def percentile(sorted_values, p):
    """Nearest-rank percentile on a non-empty, ascending list."""
    if not sorted_values:
        return None
    rank = max(1, int(round((p / 100.0) * len(sorted_values) + 0.4999999)))
    return sorted_values[min(rank, len(sorted_values)) - 1]


class Recorder:
    def __init__(self):
        self.lock = threading.Lock()
        self.latencies = []
        self.errors = Counter()
        self.total = 0
        self.fallbacks = 0
        self.status_counts = Counter()

    def record(self, latency_ms, fallback):
        with self.lock:
            self.total += 1
            self.latencies.append(latency_ms)
            if fallback:
                self.fallbacks += 1

    def record_error(self, kind):
        with self.lock:
            self.total += 1
            self.errors[kind] += 1
            self.latencies.append(None)


def make_connection(host, port, timeout):
    return http.client.HTTPConnection(host, port, timeout=timeout)


def run_phase(args, phase, duration, rate, workers, recorder, stop_event):
    """Run one measurement phase and return the wall-clock seconds it took."""
    host, port = args.host, args.port
    total_slots = int(rate * duration) if rate > 0 else 0
    state = {"next_slot": 0}
    slot_lock = threading.Lock()
    started_at = time.perf_counter()
    deadline = started_at + duration
    count = len(args._user_pool)

    def next_user(rng):
        return args._user_pool[rng.randrange(count)]

    def worker(worker_index):
        rng = random.Random(args.seed * 1000 + worker_index + (0 if phase == "measure" else 7))
        conn = None
        try:
            while True:
                if rate > 0:
                    with slot_lock:
                        slot = state["next_slot"]
                        if slot >= total_slots:
                            return
                        state["next_slot"] = slot + 1
                    due = started_at + slot / float(rate)
                    delay = due - time.perf_counter()
                    if delay > 0:
                        time.sleep(delay)
                    if time.perf_counter() >= deadline + 0.5:
                        return
                else:
                    if time.perf_counter() >= deadline:
                        return
                path = "/api/v1/recommend?userId=%d&scene=home&count=20&device=web" % next_user(rng)
                t0 = time.perf_counter()
                ok = False
                fallback = False
                error_kind = None
                try:
                    if conn is None:
                        conn = make_connection(host, port, args.timeout)
                    conn.request("GET", path, headers={"Accept": "application/json", "Connection": "keep-alive"})
                    resp = conn.getresponse()
                    body = resp.read()
                    t1 = time.perf_counter()
                    if resp.status != 200:
                        error_kind = "http_%d" % resp.status
                    else:
                        try:
                            payload = json.loads(body)
                            if not isinstance(payload.get("items"), list) or len(payload["items"]) == 0:
                                error_kind = "invalid_body"
                            else:
                                fallback = bool(payload.get("fallback"))
                                ok = True
                        except (ValueError, TypeError, AttributeError):
                            error_kind = "invalid_json"
                except Exception as exc:  # noqa: BLE001 - classify every transport failure
                    t1 = time.perf_counter()
                    error_kind = type(exc).__name__
                    try:
                        if conn is not None:
                            conn.close()
                    finally:
                        conn = None
                if ok:
                    recorder.record((t1 - t0) * 1000.0, fallback)
                else:
                    recorder.record_error(error_kind or "unknown")
                if phase == "warmup" and stop_event.is_set():
                    return
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:  # noqa: BLE001 - closing a dead test connection
                    pass

    threads = []
    for i in range(workers):
        t = threading.Thread(target=worker, args=(i,), name="bench-%s-%d" % (phase, i), daemon=True)
        t.start()
        threads.append(t)
    for t in threads:
        t.join()
    return time.perf_counter() - started_at


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--rate", type=float, default=1000.0,
                        help="target requests/second (0 = closed loop, max throughput)")
    parser.add_argument("--concurrency", type=int, default=64)
    parser.add_argument("--duration", type=float, default=30.0, help="measured seconds")
    parser.add_argument("--warmup", type=float, default=8.0,
                        help="warm-up seconds (closed loop); 0 disables")
    parser.add_argument("--users", type=int, default=6040,
                        help="user ids are sampled uniformly from 1..users")
    parser.add_argument("--seed", type=int, default=20261223)
    parser.add_argument("--timeout", type=float, default=10.0, help="per-request socket timeout (s)")
    parser.add_argument("--target-qps", type=float, default=None)
    parser.add_argument("--target-p99-ms", type=float, default=None)
    parser.add_argument("--output", default=None, help="write the JSON summary here")
    parser.add_argument("--strict", action="store_true", help="exit 1 on errors or a missed target")
    args = parser.parse_args()

    parsed = urlparse(args.base_url)
    args.host = parsed.hostname or "127.0.0.1"
    args.port = parsed.port or 80
    args._user_pool = list(range(1, args.users + 1))
    if args.concurrency < 1 or args.duration <= 0:
        parser.error("--concurrency must be >= 1 and --duration > 0")

    # Preflight: fail fast rather than recording a wall of connection errors.
    try:
        conn = make_connection(args.host, args.port, args.timeout)
        conn.request("GET", "/api/v1/health")
        resp = conn.getresponse()
        health = json.loads(resp.read())
        conn.close()
        if resp.status != 200 or health.get("status") != "UP":
            raise RuntimeError("health check failed: %s %r" % (resp.status, health))
    except Exception as exc:  # noqa: BLE001
        print("preflight failed: %s" % exc, file=sys.stderr)
        return 2

    rec = Recorder()
    stop_event = threading.Event()

    warmup_seconds = 0.0
    if args.warmup > 0:
        warm_rec = Recorder()
        warmup_seconds = run_phase(args, "warmup", args.warmup, 0.0, args.concurrency, warm_rec, stop_event)

    phase_started = time.perf_counter()
    elapsed = run_phase(args, "measure", args.duration, args.rate, args.concurrency, rec, stop_event)
    wall = time.perf_counter() - phase_started

    latencies = sorted(v for v in rec.latencies if v is not None)
    total = rec.total
    errors = sum(rec.errors.values())
    achieved_qps = total / elapsed if elapsed > 0 else 0.0
    summary = {
        "config": {
            "base_url": args.base_url,
            "endpoint": "/api/v1/recommend?userId=<uniform 1..%d>&scene=home&count=20&device=web" % args.users,
            "mode": "fixed-rate" if args.rate > 0 else "closed-loop",
            "target_rate_qps": args.rate if args.rate > 0 else None,
            "concurrency": args.concurrency,
            "duration_seconds": args.duration,
            "warmup_seconds": round(warmup_seconds, 2),
            "users": args.users,
            "seed": args.seed,
            "timeout_seconds": args.timeout,
        },
        "environment": {
            "hostname": platform.node(),
            "platform": platform.platform(),
            "python": platform.python_version(),
            "cpu_count": os.cpu_count(),
            "server_health": health,
        },
        "result": {
            "requests": total,
            "elapsed_seconds": round(elapsed, 3),
            "wall_seconds": round(wall, 3),
            "achieved_qps": round(achieved_qps, 1),
            "errors": errors,
            "error_rate": round(errors / total, 6) if total else None,
            "error_breakdown": dict(rec.errors),
            "fallback_responses": rec.fallbacks,
            "fallback_rate": round(rec.fallbacks / total, 6) if total else None,
            "latency_ms": {
                "mean": round(statistics.fmean(latencies), 2) if latencies else None,
                "min": round(latencies[0], 2) if latencies else None,
                "p50": round(percentile(latencies, 50), 2) if latencies else None,
                "p90": round(percentile(latencies, 90), 2) if latencies else None,
                "p95": round(percentile(latencies, 95), 2) if latencies else None,
                "p99": round(percentile(latencies, 99), 2) if latencies else None,
                "p999": round(percentile(latencies, 99.9), 2) if latencies else None,
                "max": round(latencies[-1], 2) if latencies else None,
                "sample_count": len(latencies),
            },
        },
    }

    slo = {}
    if args.target_qps is not None:
        slo["target_qps"] = args.target_qps
        slo["achieved_qps"] = round(achieved_qps, 1)
        slo["qps_met"] = achieved_qps >= args.target_qps * 0.99
    if args.target_p99_ms is not None:
        p99 = percentile(latencies, 99) if latencies else None
        slo["target_p99_ms"] = args.target_p99_ms
        slo["measured_p99_ms"] = round(p99, 2) if p99 is not None else None
        slo["p99_met"] = p99 is not None and p99 <= args.target_p99_ms
    if slo:
        slo["met"] = all(v is True for k, v in slo.items() if k.endswith("_met"))
        summary["slo"] = slo

    text = json.dumps(summary, ensure_ascii=False, indent=2)
    print(text)
    if args.output:
        with open(args.output, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")

    if args.strict and (errors > 0 or (slo and not slo.get("met", True))):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
