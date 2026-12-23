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
    sample = sorted(random.Random(args.seed).sample(all_users, args.users))
    wanted = set(sample)

    # Seed positive history: rating >= 4 maps to action_type 4 (finish) and 5 (like).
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
            fallback_users += 1
            reasons[data.get("fallbackReason", "?")] += 1
        categories = [it["categoryId"] for it in items]
        authors = [it["authorId"] for it in items]
        ids = [it["videoId"] for it in items]
        for it in items:
            primary[it["recallChannel"]] += 1
        returned_ids.update(ids)
        distinct_categories.append(len(set(categories)))
        distinct_authors.append(len(set(authors)))
        overlap = len(set(ids) & positive_history[uid])
        overlaps.append(overlap)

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
    if args.output:
        Path(args.output).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
