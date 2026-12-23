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

中文学习说明（只加注释，不改行为）：
    这个脚本要回答的问题只有一个：在「客户端按固定节奏发请求」时，服务端还能不能守住延迟。
    两条容易混淆的主线，读代码时请分开看：
      1) 发请求的节奏（SLOT）：固定速率模式先算出总槽数 = rate × duration；64 个线程用
         「共享计数器 + 锁」抢下一个槽号，然后 sleep 到 `开始时间 + 槽号/rate` 的绝对时刻。
         槽号是全体线程共享的，所以不管哪个线程抢到，全体的发送节奏都是 rate QPS。**如果服务端
         变慢，线程会追不上时间表——此时 achieved_qps 会下降，而不是脚本自动减速掩盖问题。**
      2) 延迟的测量（LATENCY）：`t0` 在 `conn.request(...)` 之前，`t1` 在 `resp.read()` 读完整
         个响应之后。所以含：TCP 已经是长连接、服务端处理、回环传输、响应体 JSON 传输。
         不包含：建连（每个 worker 只建一次，失败才重连）。客户端看到的延迟 ≠ 服务端 costMs。
    为什么用 threading 而不是 asyncio？因为每个线程的阻塞型 http.client 调用最简单、且 Python
    GIL 在 socket I/O 等待时会释放，64 个线程足够打满本次压测目标。注意瓶颈也可能是 Python
    客户端自身（GC/线程切换）；本文结果只对这台机器、这段配置负责。
    warmup 用闭环（rate=0）尽快发、结果丢掉：目的是让 JVM JIT 编译、类加载、连接池与 OS 页缓存
    预热到接近稳定态——但它**也会写 rec_log**，而且不是被测阶段。measure 前的所有异常都会被
    分类计入 error_breakdown（http_xxx / invalid_json / invalid_body / 超时异常类名），fallback=true
    是正常 200 响应，单独统计，不算 error。分位数用 nearest-rank，见 percentile()。
    `--strict` 时才以退出码表达「出错或未达 SLO」；默认只要跑完就返回 0（便于人工看报告）。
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
    """Nearest-rank percentile on a non-empty, ascending list.

    中文：nearest-rank 的意思是「第 ceil(p% × N) 个观测值」；这里用 round(...+0.4999999)
    近似 ceil，避免浮点误差把 99 分位算成相邻下标。索引再 min(rank, N)-1 防越界。
    N=30,000 时 p99 取第 29,700 个（升序）。percentile 需要传入**已排序**列表。
    """
    if not sorted_values:
        return None
    rank = max(1, int(round((p / 100.0) * len(sorted_values) + 0.4999999)))
    return sorted_values[min(rank, len(sorted_values)) - 1]


class Recorder:
    """线程安全的统计收集器：所有 worker 都往同一个对象里记结果。

    中文：`total` 是「所有尝试」的计数（成功 + 错误）；`latencies` 只为成功请求保存延迟，
    并且与 total 对齐——record_error 会往 latencies 里 append None，因此末尾 `latencies = [v for v
    in latencies if v is not None]` 之后 sample_count 就等于成功数。`errors` 是 Counter：
    key 是错误类别（`http_503`、`TimeoutError`、`invalid_json`…），value 是次数；
    `fallbacks` 统计 200 但 fallback=true 的响应（正常降级，不是错误）。锁只包住 append/自增，
    不在锁内做 HTTP 请求或 JSON 解析，避免所有 worker 串行化。
    """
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
    """Run one measurement phase and return the wall-clock seconds it took.

    中文：一次 phase = 起 N 个 worker 线程 → 等它们全部退出 → 返回历时。phase 只用于命名线程与
    区分随机种子（measure 用 seed*1000+i，warmup 用 seed*1000+i+7）；真正的「是否 warmup」由外部
    传入的 rate 决定：warmup 固定 rate=0（闭环），measure 用用户给的 rate（固定速率或闭环）。
    固定速率下 `total_slots = int(rate*duration)`，所有 worker 共享 `state["next_slot"]`；
    每个槽绝对到期时间 due = started_at + slot/rate，所以不会漂移。若已经落后于 due，则不额外
    sleep 直接发；若落后超过 deadline+0.5 秒，剩余槽直接放弃（因此 requests 可能 < total_slots，
    这是「服务端没顶住」的真实信号，而不是偷偷把目标降下来）。
    闭环模式（rate=0）没有槽，worker 收到响应就发下一条，直到 now >= deadline。该模式下并发
    固定为 workers，吞吐由服务端延迟决定（吞吐 ≈ 并发 / 平均延迟）。
    每个 worker 独立 rng 抽用户（有放回均匀 1..users），保持可复现；对每条请求复用同一
    HTTPConnection（keep-alive），异常时关闭重建。计时 t0 在 request() 前、t1 在 read() 后，
    不含建连与 JSON 校验时间（t1 之后才 json.loads，避免把客户端解析算进服务端延迟）。
    服务端返回非 200、空 items、非法 JSON 都分别归类为错误；200 且 items 非空才算成功。
    """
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
        # 每个 worker 自己的 RNG：相同 seed 下，同样的线程调度大致产生同样的用户序列；measure 与
        # warmup 的种子偏移 +7，避免 warmup 与正式阶段用户顺序完全一致（让缓存命中分布略有变化）。
        rng = random.Random(args.seed * 1000 + worker_index + (0 if phase == "measure" else 7))
        conn = None
        try:
            while True:
                if rate > 0:
                    # 抢下一个全局槽号 —— 所有线程共享 next_slot，这是「固定速率」的关键。
                    # 整个读改写放在 slot_lock 里，保证不会两个线程拿到同一个槽。
                    with slot_lock:
                        slot = state["next_slot"]
                        if slot >= total_slots:
                            return
                        state["next_slot"] = slot + 1
                    due = started_at + slot / float(rate)
                    delay = due - time.perf_counter()
                    if delay > 0:
                        time.sleep(delay)
                    # 若调度/服务端处理太慢，已经落后 deadline+0.5s 以上的槽不再补发，直接退出。
                    # 这会造成 requests < rate*duration，从而 achieved_qps < rate —— 如实反映
                    # 「目标速率没打满」，而不是暂停计时器。
                    if time.perf_counter() >= deadline + 0.5:
                        return
                else:
                    # 闭环：没有节奏约束，完成上一条就在截止前尽快发下一条。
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
                    # 长连接：一个 worker 复用同一连接（HTTP/1.1 keep-alive），所以测的是服务端
                    # 处理延迟，不含 TCP 握手。超时由 HTTPConnection(timeout=...) 控制。
                    conn.request("GET", path, headers={"Accept": "application/json", "Connection": "keep-alive"})
                    resp = conn.getresponse()
                    body = resp.read()
                    t1 = time.perf_counter()
                    # 先停表再解析 JSON：客户端 json.loads 的 CPU 时间不应算作服务端延迟。
                    # 成功判定：HTTP 200 且响应里 items 是非空 list。fallback=true 仍是成功响应。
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
                    # 传输层异常（超时/连接被重置/服务端断开等）：按异常类名归类，关闭这个连接以便
                    # 下一个请求重连；不重试、不丢弃 failed 记录。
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
                # warmup 的 stop_event 目前不会被 main 置位（warmup 由 duration 自然结束），
                # 这是留给外部提前停止的钩子；measure 阶段不看 stop_event。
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
        # worker 用 daemon 线程；主线程会 join 全部 worker，所以正常路径不会留下悬挂线程。
        # 如果某个 worker 卡在 socket 上，timeout 也会让它最终退出。
        t = threading.Thread(target=worker, args=(i,), name="bench-%s-%d" % (phase, i), daemon=True)
        t.start()
        threads.append(t)
    for t in threads:
        t.join()
    return time.perf_counter() - started_at


def main():
    # 参数默认值就是 docs/RESULTS.md 中第一次压测使用的配置；修改默认值时记得同步 README/RESULTS。
    # `--rate 0` 切换到闭环；`--target-qps`/`--target-p99-ms` 只影响 SLO 判定与 --strict 退出码。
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
    # 用户池 = 1..users 的连续整数，与 MovieLens 预处理后的 app_user.id 一一对应（1-based 自增）。
    # 采样是有放回的均匀分布：每次 randrange(count) 独立抽取。真实流量当然不是均匀的，这是 MVP 基准
    # 的简化，文档里不要把它说成「生产流量模型」。
    args._user_pool = list(range(1, args.users + 1))
    if args.concurrency < 1 or args.duration <= 0:
        parser.error("--concurrency must be >= 1 and --duration > 0")

    # Preflight: fail fast rather than recording a wall of connection errors.
    # 中文：先 GET /api/v1/health 并要求 status=UP；连不上/未就绪就立刻返回退出码 2，避免把「服务
    # 根本没起」误报成一堆连接错误。health 的返回快照会存进 environment.server_health，方便对账
    # （videos/users/actions/clock/storage 都在里面）。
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
        # warmup 永远用闭环（rate=0）；它的结果只用于记录耗时，不影响统计。warmup 也会写 rec_log。
        warmup_seconds = run_phase(args, "warmup", args.warmup, 0.0, args.concurrency, warm_rec, stop_event)

    phase_started = time.perf_counter()
    # 正式测量阶段：elapsed 只量 measure 本身（warmup 不计入 achieved_qps）。wall 包含启动/join 的
    # 线程收尾开销，仅作参考；报告里的 achieved_qps 用 total / elapsed。
    elapsed = run_phase(args, "measure", args.duration, args.rate, args.concurrency, rec, stop_event)
    wall = time.perf_counter() - phase_started

    latencies = sorted(v for v in rec.latencies if v is not None)
    total = rec.total
    errors = sum(rec.errors.values())
    # achieved_qps = 实际发完并收到响应的请求数 / 实测耗时（不是 target rate，也不是总槽数）。
    # 注意若固定速率下服务端跟不上，total 会小于 rate*duration，achieved_qps 随之下降。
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
                # 只有成功请求参与延迟分位（错误请求没有 t1 可量；错误率单列）。
                # mean 用 statistics.fmean（float 平均），分位用上面的 nearest-rank。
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
        # 允许 1% 的吞吐容差（999.9 vs 1000 这种舍入/调度误差）；若把目标当作硬下限，
        # 原始 achieved_qps 字段仍然保留，可据此重新判定。
        slo["qps_met"] = achieved_qps >= args.target_qps * 0.99
    if args.target_p99_ms is not None:
        p99 = percentile(latencies, 99) if latencies else None
        slo["target_p99_ms"] = args.target_p99_ms
        slo["measured_p99_ms"] = round(p99, 2) if p99 is not None else None
        # P99 必须 <= 目标（含等号）；没有成功样本时 p99=None → 不算 met。
        slo["p99_met"] = p99 is not None and p99 <= args.target_p99_ms
    if slo:
        # 所有 *_met 都为 True 才算 met；未传 target 时 slo 字段整体不出现。
        slo["met"] = all(v is True for k, v in slo.items() if k.endswith("_met"))
        summary["slo"] = slo

    text = json.dumps(summary, ensure_ascii=False, indent=2)
    print(text)
    # --output 用 UTF-8、末尾带一个换行；docs/benchmarks/*.json 就是脚本原样写出的文件。
    if args.output:
        with open(args.output, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")

    if args.strict and (errors > 0 or (slo and not slo.get("met", True))):
        # 只有显式 --strict 才把失败反映到退出码；默认退出 0 表示「压测本身完成」。
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
