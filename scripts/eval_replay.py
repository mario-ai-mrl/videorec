#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Read-only quality snapshot of the live recommendation pipeline.

Samples N users deterministically, calls GET /api/v1/recommend for each of them and reports:
channel mix (primary recall channel of the 20 returned items), category / author diversity,
how many returned videos the user had already rated positively (rating >= 4) in the seed data,
and fallback rate. It does not measure relevance with a held-out click model; it is a sanity
check of the v1 behaviour, not an offline evaluation of business metrics.

Usage:
    python scripts/eval_replay.py --data-dir .local --users 200 --seed 42

中文学习说明（只加注释，不改行为）：
    这是「在线回放式行为快照」，不是离线评测。它按固定 seed 抽 200 个用户，逐个请求推荐接口，
    统计返回结果的渠道占比、类目/作者多样性、命中用户已有正反馈的比例。请特别理解以下边界：
      * 采样 `random.Random(seed).sample(all_users, users)` **无放回**，再 sorted，保证同一 seed
        得到同一批用户；用户池来自 `user_actions.csv` 里出现过的 user_id（不是 app_user 全表）。
        所以本次 200 人 = 6,040 个有行为的用户中抽 200，抽样结果可复现。
      * 正反馈历史 = `action_type >= 4`（对应 prepare 映射：rating>=4 → like/finish），从
        `user_actions.csv` 的 **seed 行** 里取。它不等同于「用户喜欢」的 ground truth，只是
        MovieLens rating 的代理。推荐结果**不会排除旧的正反馈**（只排除近 7 天已看），所以
        historyOverlap>0 是预期现象，不是泄漏指标；也不代表准确率。
      * `channelShare` 按每条 item 的**主** recallChannel 计数（不是 recallChannels 全部来源）；
        所以四路占比加起来 = 100%。它反映配额 + 排序后「谁排到了前面」，不是单独的召回量。
      * 脚本是**串行**发请求（一条条等响应），用于正确性/分布快照；不要用它测吞吐。
      * 某个用户请求失败会打印 ERROR 并继续，`requests = len(sample) - errors`；所以报告里
        errors 单独列出，避免「部分样本冒充完整」。
      * 所有指标以 JSON 里的 `metricDefinitions` 为准；docs/RESULTS.md 第 6 节引用这里的定义。
"""

from __future__ import annotations

import argparse
import csv
import json
import random
import urllib.parse
import urllib.request
from collections import Counter
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parent.parent


def get_json(url: str, timeout: float) -> dict:
    # 极简 GET：urllib 默认不带 keep-alive 复用；这里只用于 200 次串行回放，不用于压测。
    # timeout 同时约束连接与读取；非 2xx 会抛 HTTPError（被下面 except 捕获并计 errors）。
    with urllib.request.urlopen(url, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--data-dir", default=str(PROJECT_DIR / ".local"))
    parser.add_argument("--users", type=int, default=200, help="number of users sampled (max 6040)")
    parser.add_argument("--count", type=int, default=20)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--timeout", type=float, default=10.0)
    parser.add_argument("--output", default="", help="optional path to also write the JSON result")
    args = parser.parse_args(argv)

    actions_path = Path(args.data_dir) / "user_actions.csv"
    if not actions_path.is_file():
        raise SystemExit(f"missing {actions_path}; run scripts/prepare_data.py first")

    all_users = sorted({int(row["user_id"]) for row in csv.DictReader(actions_path.open(encoding="utf-8", newline=""))})
    if args.users > len(all_users):
        raise SystemExit(f"--users={args.users} exceeds dataset users {len(all_users)}")
    # 确定性抽样：同 seed → 同一批用户；sorted 让遍历顺序固定（也方便 diff 两次输出）。
    sample = sorted(random.Random(args.seed).sample(all_users, args.users))
    wanted = set(sample)

    # Seed positive history: rating >= 4 maps to action_type 4 (finish) and 5 (like).
    # 中文：只统计 action_type >= 4 的 seed 行；上报接口写入的 origin='report' 行也在同一 CSV 中
    # （若有），但本脚本默认读的是 prepare_data 生成的原始 .local/user_actions.csv。若你另外导出了
    # 带上报的新 CSV，这里的「已有正反馈」含义会随之变化，请在引用数字时说明数据源。
    positive_history = {u: set() for u in sample}
    with actions_path.open(encoding="utf-8", newline="") as fh:
        for row in csv.DictReader(fh):
            uid = int(row["user_id"])
            if uid in wanted and int(row["action_type"]) >= 4:
                positive_history[uid].add(int(row["video_id"]))

    primary = Counter()
    reasons = Counter()
    max_consecutive_same_category = 0
    distinct_categories = []
    distinct_authors = []
    overlaps = []
    returned_ids = Counter()
    per_user = []
    fallback_users = 0
    errors = 0

    for uid in sample:
        params = urllib.parse.urlencode({"userId": uid, "scene": "home", "device": "web", "count": args.count})
        url = f"{args.base_url}/api/v1/recommend?{params}"
        try:
            data = get_json(url, args.timeout)
        except Exception as exc:  # report and continue; a partial sample must not look complete
            errors += 1
            print(f"ERROR user {uid}: {exc}")
            continue
        items = data.get("items", [])
        if data.get("fallback"):
            # fallback 单独计数（不是 error）；本数据集抽到的 200 人都有正反馈历史，所以本次为 0。
            fallback_users += 1
            reasons[data.get("fallbackReason", "?")] += 1
        categories = [it["categoryId"] for it in items]
        authors = [it["authorId"] for it in items]
        ids = [it["videoId"] for it in items]
        for it in items:
            # 只按**主**来源（recallChannel）计数；一条 item 可能来自多路，但占比合计应为 100%，便于读。
            primary[it["recallChannel"]] += 1
        returned_ids.update(ids)
        distinct_categories.append(len(set(categories)))
        distinct_authors.append(len(set(authors)))
        overlap = len(set(ids) & positive_history[uid])
        overlaps.append(overlap)

        # 相邻同类目最长连续段：从 0 开始计，遇到同一类目 run++，否则重置为 1；取全体用户最大值。
        # 注意这里没有区分「窗口打散」是否触发，只观察结果；max 4 与单测的 maxPerCategory=4 一致，
        # 但这不是硬约束证明（打散会在窗口内换类目，见 RerankService）。
        run = 0
        prev = object()
        for c in categories:
            if c == prev:
                run += 1
            else:
                run = 1
            prev = c
            max_consecutive_same_category = max(max_consecutive_same_category, run)
        per_user.append({"userId": uid, "count": len(items), "fallback": bool(data.get("fallback")),
                         "primary": dict(Counter(it["recallChannel"] for it in items)),
                         "distinctCategories": len(set(categories)), "historyOverlap": overlap})

    total_items = sum(primary.values())
    # 占比保留 4 位小数（0.419 表示 41.9%）；按 items 次数从高到低排序。total_items=0 时避免除零。
    channel_share = {k: {"items": v, "share": round(v / total_items, 4) if total_items else 0.0}
                     for k, v in primary.most_common()}
    result = {
        "config": {"baseUrl": args.base_url, "users": args.users, "count": args.count, "seed": args.seed,
                   "sample": "uniform random without replacement from user ids in user_actions.csv"},
        "metricDefinitions": {
            "channelShare": "share of returned items by primary recallChannel",
            "historyOverlap": "returned videos that already appear in the user's seed positive history "
                              "(action_type >= 4, i.e. rating >= 4); earlier positive items are not excluded",
            "distinctCategoriesPerUser": "distinct categoryId values among returned items",
            "fallbackUsers": "users whose response had fallback=true",
            "maxConsecutiveSameCategory": "longest run of adjacent items in the same category, over all users",
        },
        "result": {
            # requests 是「成功拿到响应的请求数」；errors 是失败数。users 是计划样本数。
            # 以下平均类指标的分母是成功响应的用户数（没成功的用户不会 append 到列表）。
            "requests": len(sample) - errors,
            "errors": errors,
            "users": args.users,
            "returnedItems": total_items,
            "fallbackUsers": fallback_users,
            "fallbackReasons": dict(reasons),
            "distinctItemsReturned": len(returned_ids),
            "channelShare": channel_share,
            "avgDistinctCategoriesPerUser": round(sum(distinct_categories) / len(distinct_categories), 2),
            "avgDistinctAuthorsPerUser": round(sum(distinct_authors) / len(distinct_authors), 2),
            "avgHistoryOverlap": round(sum(overlaps) / len(overlaps), 2),
            "usersWithAnyHistoryOverlap": sum(1 for x in overlaps if x > 0),
            "maxConsecutiveSameCategory": max_consecutive_same_category,
        },
        "perUser": per_user,
    }
    text = json.dumps(result, ensure_ascii=False, indent=2)
    # --output 用 UTF-8 写 JSON（ensure_ascii=False 保留中文 reason 等）；标准输出也打印整份结果。
    # docs/replay-200.json 就是 `--users 200 --seed 42 --output docs/replay-200.json` 的产物。
    if args.output:
        Path(args.output).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
