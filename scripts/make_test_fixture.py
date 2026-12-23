#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generate the small, committed test fixture used by ``mvn test``.

The real demo dataset is built from MovieLens 1M by ``scripts/prepare_data.py`` and lives in the
gitignored ``.local/`` directory.  Tests must not depend on it (or on the raw dataset), so this
script writes a hand-designed 30-video / 7-user fixture to ``src/test/resources/fixture`` in the
exact same CSV + manifest format that the application bootstrap consumes.

Every value is a literal or derived from a fixed reference time, so the output is deterministic
(plain CSV, Unix newlines).  Run::

    python scripts/make_test_fixture.py

The fixture intentionally contains edge cases:
* video 29 is offline (status=0) and video 30 is blacklisted (blacklisted=1), both appear in the
  hot list and among ItemCF neighbours of the user-1 seeds to prove they are filtered;
* video 3 ("深空回声") and video 28 ("深空  回声") have the same normalised title (dedupe);
* authors repeat (max 2 per author) and categories have up to 5 available items (max 4/category);
* user 1 has recent positives + old actions, user 2 has no actions, user 3 only a click,
  user 4 has watched every available video (all-watched -> filtered_empty fallback),
  user 5 watched 10 days ago (outside the 7-day window), user 6 has a watched action exactly on
  the 7-day boundary and one 1 second outside it, user 7 only has an old click and is used to
  exercise report-then-recommend;
* the simulated "now" is 2027-01-15T08:00:00Z = epoch 1800000000.

中文学习说明：`mvn test` 不依赖 MovieLens/.local，也不访问网络——它读的就是本脚本生成并提交在
`src/test/resources/fixture/` 的这份 30 视频 / 7 用户夹具（同样格式的 CSV + manifest.json）。
所以测试是确定性的、快的，也不会因为真实数据变化而飘。这个脚本是“手工设计的数据”：每个用户/
视频都有明确用途（user 1 有近期正反馈+旧行为、user 2 无行为→no_history、user 3 只有点击→不算
正反馈也不够未看、user 4 看完了全部可推视频→filtered_empty、user 5 的已看在 10 天前已过期、
user 6 卡在 7 天边界、user 7 用来演示“先上报再推荐”；video 29 下架、30 黑名单、3 与 28 是归一化
后同标题、同作者/同类目故意超过限额）。改推荐规则或测试期望时，先来这里看每个边界值的意图；
改完夹具后要重跑本脚本（manifest 里的 sha256/计数会更新）。与 prepare_data.py 共享同一套 CSV
表头和 manifest 字段，但数据不是从 MovieLens 来的——它只是同样的“形状”。
"""

from __future__ import annotations

import csv
import hashlib
import json
from pathlib import Path
from typing import Iterable, List, Sequence

REF_ISO = "2027-01-15T08:00:00Z"
REF_TS = 1_800_000_000
DAY = 86_400
PROJECT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_OUT = PROJECT_DIR / "src" / "test" / "resources" / "fixture"

CATEGORIES = [
    (1, "动画", "Animation", 5),
    (2, "科幻", "Sci-Fi", 5),
    (3, "喜剧", "Comedy", 5),
    (4, "悬疑", "Mystery", 5),
    (5, "爱情", "Romance", 4),
    (6, "纪录片", "Documentary", 4),
]
CATEGORY_NAME = {cid: name for cid, name, _, _ in CATEGORIES}

NEW_IDS = {3, 10, 11, 19, 20, 24, 27, 28}
OFFLINE_ID = 29
BLACKLISTED_ID = 30

# rank -> video id. All 28 available videos occur once, plus the offline and blacklisted ones.
HOT_ORDER = [
    22, 14, 8, 30, 19, 5, 1, 11, 26, 3, 16, 28, 7, 13, 2, 24, 9, 17,
    20, 6, 25, 12, 4, 23, 15, 27, 10, 18, 21, 29,
]


def write_csv(path: Path, header: Sequence[str], rows: Iterable[Sequence[object]]) -> int:
    count = 0
    with path.open("w", encoding="utf-8", newline="") as fh:
        writer = csv.writer(fh, lineterminator="\n", quoting=csv.QUOTE_MINIMAL)
        writer.writerow(header)
        for row in rows:
            writer.writerow(["" if value is None else value for value in row])
            count += 1
    return count


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 16), b""):
            digest.update(chunk)
    return digest.hexdigest()


def video_category(video_id: int) -> int:
    if video_id == OFFLINE_ID:
        return 1
    if video_id == BLACKLISTED_ID:
        return 2
    return (video_id - 1) % 6 + 1


def build_videos():
    rows = []
    for vid in range(1, 31):
        category_id = video_category(vid)
        if vid == 3:
            title = "深空回声"
        elif vid == 28:
            title = "深空  回声"
        elif vid == OFFLINE_ID:
            title = "已下架影片"
        elif vid == BLACKLISTED_ID:
            title = "黑名单影片"
        else:
            title = f"样本影片{vid:02d}"
        tags = f"{CATEGORY_NAME[category_id]}|主题{(vid - 1) % 5}"
        duration = 60 + (vid % 5) * 15
        author_id = 101 + (vid - 1) % 12
        author_name = f"创作者{author_id}"
        if vid == OFFLINE_ID:
            play_count, like_count, status, blacklisted = 500, 50, 0, 0
            publish_time = REF_TS - 3 * DAY
        elif vid == BLACKLISTED_ID:
            play_count, like_count, status, blacklisted = 900, 90, 1, 1
            publish_time = REF_TS - 2 * DAY
        else:
            play_count, like_count, status, blacklisted = 10_000 - vid * 100, (10_000 - vid * 100) // 10, 1, 0
            if vid in NEW_IDS:
                publish_time = REF_TS - (2 + vid % 5) * DAY
            else:
                publish_time = REF_TS - (30 + vid) * DAY
        rows.append((
            vid, title, category_id, tags, duration, author_id, author_name,
            f"/covers/{vid}.svg", play_count, like_count, status, blacklisted,
            publish_time, REF_TS - 300 * DAY,
        ))
    return rows


def video_duration(vid: int) -> int:
    return 60 + (vid % 5) * 15


def action(user_id: int, video_id: int, action_type: int, rating, seconds_ago: int,
           play_duration: int | None = None, device: str = "web"):
    if play_duration is None:
        if action_type in (4, 5, 6, 7):
            play_duration = video_duration(video_id)
        elif action_type == 3:
            play_duration = 30
        else:
            play_duration = 0
    return (user_id, video_id, action_type, rating, play_duration, "home", device, "seed",
            REF_TS - seconds_ago)


def build_actions():
    rows = []
    # user 1: recent positive history (v1, v2, v5), an old play and a recent click.
    rows.append(action(1, 8, 3, None, 20 * DAY))
    rows.append(action(1, 5, 4, 4, 3 * DAY))
    rows.append(action(1, 2, 5, 5, 2 * DAY))
    rows.append(action(1, 1, 4, 5, 1 * DAY))
    rows.append(action(1, 10, 2, None, 6 * 3600))
    # user 2: no actions at all -> no_history.
    # user 3: a single click -> still no positive history -> no_history.
    rows.append(action(3, 1, 2, None, 1 * DAY, device="ios"))
    # user 4: watched every available video in the last day -> filtered_empty.
    rows.append(action(4, 1, 4, 5, 1 * DAY))
    for vid in range(2, 29):
        rows.append(action(4, vid, 3, None, 1 * DAY, device="android"))
    # user 5: positives and watched actions 10 days ago -> outside the 7-day watched window.
    rows.append(action(5, 1, 4, 5, 10 * DAY))
    rows.append(action(5, 3, 3, None, 10 * DAY))
    # user 6: watched exactly on the 7-day boundary (v12) and one second earlier (v13).
    rows.append(action(6, 11, 5, 5, 1 * DAY))
    rows.append(action(6, 13, 3, None, 7 * DAY + 1))
    rows.append(action(6, 12, 3, None, 7 * DAY))
    # user 7: only an old click -> no_history until the test reports a like.
    rows.append(action(7, 1, 2, None, 20 * DAY))
    rows.sort(key=lambda r: (r[0], r[8], r[1], r[2]))
    return rows


def build_similarity():
    rows = []
    available = list(range(1, 29))
    for seed in available:
        same = [other for other in available
                if other != seed and video_category(other) == video_category(seed)]
        same.sort(key=lambda other: (abs(other - seed), other))
        for rank, other in enumerate(same, start=1):
            rows.append((seed, other, round(1.0 / (1 + rank), 3), 20 + rank))
        if seed in (1, 2, 5):
            # Deliberately attractive but unavailable neighbours: itemcf must skip both.
            rows.append((seed, OFFLINE_ID, 0.995, 99))
            rows.append((seed, BLACKLISTED_ID, 0.994, 98))
    return rows


def main() -> int:
    out_dir = DEFAULT_OUT
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale in ("manifest.json", "categories.csv", "users.csv", "videos.csv",
                  "user_actions.csv", "item_similarity.csv", "hot_videos.csv"):
        (out_dir / stale).unlink(missing_ok=True)

    videos = build_videos()
    actions = build_actions()
    similarity = build_similarity()
    hot = [(rank, vid, max(100.0, 1000.0 - rank * 20)) for rank, vid in enumerate(HOT_ORDER, start=1)]
    users = []
    profile_tags = {
        1: "动画|科幻|爱情", 2: "喜剧", 3: "悬疑", 4: "动画|喜剧|爱情",
        5: "动画|纪录片", 6: "爱情|科幻", 7: "科幻|悬疑",
    }
    for uid in range(1, 8):
        users.append((uid, f"测试用户{uid}", "F" if uid % 2 else "M", 20 + uid, uid % 5,
                      profile_tags[uid], REF_TS - 200 * DAY))

    files = {
        "categories.csv": ["id", "name", "source_genre", "movie_count"],
        "users.csv": ["id", "username", "gender", "age", "occupation", "tags", "create_time"],
        "videos.csv": ["id", "title", "category_id", "tags", "duration_sec", "author_id",
                       "author_name", "cover_url", "play_count", "like_count", "status",
                       "blacklisted", "publish_time", "create_time"],
        "user_actions.csv": ["user_id", "video_id", "action_type", "rating", "play_duration_sec",
                             "scene", "device", "origin", "create_time"],
        "item_similarity.csv": ["item_id", "similar_item_id", "score", "cooccur"],
        "hot_videos.csv": ["rank_no", "video_id", "score"],
    }
    write_csv(out_dir / "categories.csv", files["categories.csv"], CATEGORIES)
    write_csv(out_dir / "users.csv", files["users.csv"], users)
    write_csv(out_dir / "videos.csv", files["videos.csv"], videos)
    write_csv(out_dir / "user_actions.csv", files["user_actions.csv"], actions)
    write_csv(out_dir / "item_similarity.csv", files["item_similarity.csv"], similarity)
    write_csv(out_dir / "hot_videos.csv", files["hot_videos.csv"], hot)

    recent_cutoff = REF_TS - 7 * DAY
    actions_recent = sum(1 for row in actions if row[8] >= recent_cutoff)
    positives = [(row[0], row[1], row[2], row[3], row[8]) for row in actions if row[2] in (4, 5, 6, 7)]
    positives_recent = sum(1 for row in positives if row[4] >= recent_cutoff)
    new_available = sum(1 for row in videos
                        if row[10] == 1 and row[11] == 0 and row[12] >= REF_TS - 14 * DAY)
    files_meta = {}
    for name in files:
        p = out_dir / name
        files_meta[name] = {"bytes": p.stat().st_size, "sha256": sha256_file(p)}

    manifest = {
        "schemaVersion": 1,
        "generator": "scripts/make_test_fixture.py",
        "seed": 0,
        "referenceTime": REF_ISO,
        "referenceEpochSeconds": REF_TS,
        "note": "Small hand-designed test fixture; NOT MovieLens data.",
        "counts": {
            "categories": len(CATEGORIES),
            "users": len(users),
            "videos": len(videos),
            "offlineVideos": sum(1 for r in videos if r[10] == 0),
            "blacklistedVideos": sum(1 for r in videos if r[11] == 1),
            "actions": len(actions),
            "positiveRatings": len(positives),
            "itemSimilarityPairs": len(similarity),
            "hotVideos": len(hot),
            "newWindowAvailableVideos": new_available,
            "actionsInRecentWindow": actions_recent,
            "positivesInRecentWindow": positives_recent,
        },
        "columns": files,
        "files": files_meta,
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"[fixture] wrote {out_dir}")
    print(f"[fixture] counts: {json.dumps(manifest['counts'], ensure_ascii=False)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
