#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build the VideoRec demo dataset from MovieLens 1M.

Input  : .tmp-dataset/ml-1m/{users,movies,ratings}.dat   (read-only, never copied)
Output : videorec/.local/*.csv + manifest.json            (gitignored, imported at startup)

What this script does
---------------------
* Reads MovieLens 1M (users / movies / ratings) with the latin-1 encoding the dataset uses.
* Maps every movie to a category + tags, synthesizes author/duration/publish-time/play-count
  with a deterministic sha256(seed, key) stream (no Python hash(), no clock, no randomness).
* Replays each user's activity on a synthetic timeline: original order is preserved, actions
  are 12 h apart and the user's latest action is 0-24 h before `--reference-time`. This makes
  the "last 7 days" window, the 7-day hot list and the "new content" window meaningful on a
  2000-2003 dataset. Timestamps are therefore synthetic; movie/user/rating facts are real.
* Writes ItemCF item-item cosine similarity from positive ratings (>=4), last <=80 positives
  per user, min co-occurrence 5, top-40 neighbours per item.
* Computes the 7-day weighted hot list from the rebased actions (top 200).
* Writes manifest.json with counts, parameters, reference time and sha256 of every file.

Usage
-----
    python scripts/prepare_data.py
    python scripts/prepare_data.py --reference-time 2026-12-23T12:00:00Z
    python scripts/prepare_data.py --ml-dir ../.tmp-dataset/ml-1m --out-dir .local

The output is byte-identical for the same inputs, seed and reference-time.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
import time
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Dict, Iterable, List, Sequence, Tuple

import numpy as np
from scipy import sparse

# --------------------------------------------------------------------------------------
# Constants shared with the Java application (see ActionTypes.java / README.md)
# --------------------------------------------------------------------------------------
ACTION_BY_RATING = {5: 5, 4: 4, 3: 3, 2: 2, 1: 1}  # 5->LIKE, 4->FINISH, 3->PLAY, 2->CLICK, 1->EXPOSE
ACTION_WEIGHTS = {1: 0.1, 2: 0.5, 3: 1.0, 4: 2.0, 5: 3.0, 6: 4.0, 7: 3.0}
ACTION_NAMES = {
    1: "expose",
    2: "click",
    3: "play",
    4: "finish",
    5: "like",
    6: "favorite",
    7: "share",
}
GENRE_ZH = {
    "Action": "动作",
    "Adventure": "冒险",
    "Animation": "动画",
    "Children's": "儿童",
    "Comedy": "喜剧",
    "Crime": "犯罪",
    "Documentary": "纪录片",
    "Drama": "剧情",
    "Fantasy": "奇幻",
    "Film-Noir": "黑色电影",
    "Horror": "恐怖",
    "Musical": "歌舞",
    "Mystery": "悬疑",
    "Romance": "爱情",
    "Sci-Fi": "科幻",
    "Thriller": "惊悚",
    "War": "战争",
    "Western": "西部",
}
VIBE_TAGS = ["治愈", "热血", "烧脑", "轻松", "经典", "宝藏"]
AUTHORS_PER_CATEGORY = 7

DEFAULT_RECENT_WINDOW_DAYS = 7
DEFAULT_NEW_WINDOW_DAYS = 14
DEFAULT_HOT_LIMIT = 200
ACTION_SPACING_SECONDS = 12 * 3600
ITEMS_PER_USER_HISTORY = 80


def log(msg: str) -> None:
    print(f"[prepare] {msg}", flush=True)


def stable_unit(seed: int, *parts: object) -> float:
    """Deterministic uniform [0,1) derived from sha256(seed|part|...)."""
    material = "|".join([str(seed), *[str(p) for p in parts]]).encode("utf-8")
    digest = hashlib.sha256(material).digest()
    return int.from_bytes(digest[:8], "big") / float(2**64)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_reference_time(raw: str | None) -> datetime:
    if not raw:
        now = datetime.now(timezone.utc).replace(minute=0, second=0, microsecond=0)
        return now
    text = raw.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise SystemExit(f"--reference-time is not ISO-8601: {raw!r} ({exc})")
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc)


def iso_utc(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def read_movies(path: Path):
    movies = []
    with path.open("r", encoding="latin-1") as fh:
        for lineno, line in enumerate(fh, 1):
            line = line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("::")
            if len(parts) != 3:
                raise SystemExit(f"movies.dat line {lineno}: expected 3 '::' fields, got {len(parts)}")
            mid, title, genres = parts
            movies.append((int(mid), title, [g.strip() for g in genres.split("|") if g.strip()]))
    return movies


def read_users(path: Path):
    users = []
    with path.open("r", encoding="latin-1") as fh:
        for lineno, line in enumerate(fh, 1):
            line = line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("::")
            if len(parts) != 5:
                raise SystemExit(f"users.dat line {lineno}: expected 5 '::' fields, got {len(parts)}")
            uid, gender, age, occupation, zipcode = parts
            users.append((int(uid), gender, int(age), int(occupation), zipcode))
    return users


def read_ratings(path: Path):
    ratings = []
    with path.open("r", encoding="latin-1") as fh:
        for lineno, line in enumerate(fh, 1):
            line = line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("::")
            if len(parts) != 4:
                raise SystemExit(f"ratings.dat line {lineno}: expected 4 '::' fields, got {len(parts)}")
            uid, mid, rating, ts = parts
            ratings.append((int(uid), int(mid), int(rating), int(ts)))
    return ratings


class CsvFile:
    """CSV writer that keeps the header line and writes Unix newlines (deterministic)."""

    def __init__(self, path: Path, header: Sequence[str]):
        self.path = path
        self.header = list(header)
        self._fh = path.open("w", encoding="utf-8", newline="")
        self._writer = csv.writer(self._fh, lineterminator="\n", quoting=csv.QUOTE_MINIMAL)
        self._writer.writerow(self.header)
        self.rows = 0

    def writerow(self, row: Sequence[object]) -> None:
        self._writer.writerow(row)
        self.rows += 1

    def close(self) -> None:
        self._fh.close()


def write_csv(path: Path, header: Sequence[str], rows: Iterable[Sequence[object]]) -> int:
    out = CsvFile(path, header)
    try:
        for row in rows:
            out.writerow(row)
    finally:
        out.close()
    return out.rows


def build_itemcf(
    positive_items_by_user: Dict[int, List[int]],
    video_ids: Sequence[int],
    args: argparse.Namespace,
    reference_time: datetime,
) -> Tuple[List[Tuple[int, int, float, int]], Dict[str, object]]:
    """Item-item cosine similarity from the users' last <=N positive items."""
    started = time.time()
    user_ids = sorted(positive_items_by_user)
    item_ids = sorted(video_ids)
    item_index = {vid: i for i, vid in enumerate(item_ids)}
    n_users, n_items = len(user_ids), len(item_ids)

    rows: List[int] = []
    cols: List[int] = []
    histories: Dict[int, List[int]] = {}
    for ui, uid in enumerate(user_ids):
        history = positive_items_by_user[uid][-args.itemcf_user_history :]
        histories[uid] = history
        for vid in history:
            rows.append(ui)
            cols.append(item_index[vid])

    data = np.ones(len(rows), dtype=np.float32)
    x = sparse.csr_matrix((data, (rows, cols)), shape=(n_users, n_items))
    x.sum_duplicates()
    x.data[:] = 1.0  # binary implicit feedback: duplicates count once
    log(f"ItemCF matrix: users={n_users}, items={n_items}, nnz={int(x.nnz)}; computing X^T X ...")

    cooccur = (x.T @ x).toarray()
    cooccur = np.rint(cooccur).astype(np.int32)
    counts = np.asarray(x.sum(axis=0)).ravel().astype(np.float32)
    denom = np.sqrt(np.outer(counts, counts))
    sim = cooccur.astype(np.float32) / np.maximum(denom, np.float32(1e-9))
    np.fill_diagonal(sim, 0.0)
    below_min = cooccur < args.itemcf_min_cooccur
    sim[below_min] = 0.0
    sim[sim < args.itemcf_min_sim] = 0.0
    del below_min

    pairs: List[Tuple[int, int, float, int]] = []
    neighbor_counts: List[int] = []
    for i, item_id in enumerate(item_ids):
        row = sim[i]
        candidates = np.flatnonzero(row > 0)
        if candidates.size == 0:
            neighbor_counts.append(0)
            continue
        if candidates.size > args.itemcf_topk:
            part = np.argpartition(row[candidates], -args.itemcf_topk)[-args.itemcf_topk :]
            candidates = candidates[part]
        # primary: score descending; secondary: item id ascending (deterministic ties)
        order = np.lexsort((candidates, -row[candidates]))[: args.itemcf_topk]
        chosen = candidates[order]
        neighbor_counts.append(int(chosen.size))
        for j in chosen:
            score = round(float(row[j]), 4)
            co = int(cooccur[i, j])
            if score > 0:
                pairs.append((int(item_id), int(item_ids[j]), score, co))

    stats = {
        "usersWithHistory": len(user_ids),
        "itemsWithNeighbours": sum(1 for n in neighbor_counts if n > 0),
        "pairs": len(pairs),
        "avgNeighboursPerItem": round(float(np.mean(neighbor_counts)), 2),
        "maxNeighbours": int(max(neighbor_counts)) if neighbor_counts else 0,
        "minNeighbours": int(min(neighbor_counts)) if neighbor_counts else 0,
        "elapsedSec": round(time.time() - started, 2),
    }
    log(
        f"ItemCF done: pairs={len(pairs)}, itemsWithNeighbours={stats['itemsWithNeighbours']}, "
        f"avg={stats['avgNeighboursPerItem']}, elapsed={stats['elapsedSec']}s"
    )
    return pairs, stats


def main(argv: Sequence[str] | None = None) -> int:
    started = time.time()
    script_dir = Path(__file__).resolve().parent
    project_dir = script_dir.parent
    workspace_dir = project_dir.parent

    parser = argparse.ArgumentParser(description="Prepare the VideoRec demo data from MovieLens 1M.")
    parser.add_argument(
        "--ml-dir",
        default=str(workspace_dir / ".tmp-dataset" / "ml-1m"),
        help="MovieLens 1M directory (default: <workspace>/.tmp-dataset/ml-1m)",
    )
    parser.add_argument("--out-dir", default=str(project_dir / ".local"), help="output directory")
    parser.add_argument("--seed", type=int, default=42, help="deterministic metadata seed")
    parser.add_argument(
        "--reference-time",
        default=None,
        help="ISO-8601 instant used as demo 'now' (default: current UTC, truncated to the hour)",
    )
    parser.add_argument("--recent-window-days", type=int, default=DEFAULT_RECENT_WINDOW_DAYS)
    parser.add_argument("--new-window-days", type=int, default=DEFAULT_NEW_WINDOW_DAYS)
    parser.add_argument("--hot-limit", type=int, default=DEFAULT_HOT_LIMIT)
    parser.add_argument("--itemcf-topk", type=int, default=40)
    parser.add_argument("--itemcf-min-cooccur", type=int, default=5)
    parser.add_argument("--itemcf-min-sim", type=float, default=0.05)
    parser.add_argument("--itemcf-user-history", type=int, default=ITEMS_PER_USER_HISTORY)
    parser.add_argument("--action-spacing-hours", type=int, default=12)
    args = parser.parse_args(argv)

    ml_dir = Path(args.ml_dir).resolve()
    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    reference_time = parse_reference_time(args.reference_time)
    ref_ts = int(reference_time.timestamp())
    log(f"MovieLens dir : {ml_dir}")
    log(f"Output dir    : {out_dir}")
    log(f"Seed          : {args.seed}")
    log(f"Reference time: {iso_utc(reference_time)} (epoch {ref_ts})")

    movies = read_movies(ml_dir / "movies.dat")
    users = read_users(ml_dir / "users.dat")
    ratings = read_ratings(ml_dir / "ratings.dat")
    log(f"Loaded raw data: users={len(users)}, movies={len(movies)}, ratings={len(ratings)}")

    # ------------------------------------------------------------------ categories
    genre_counter: Counter = Counter()
    for _, _, genres in movies:
        for g in genres:
            genre_counter[g] += 1
    genre_order = sorted(genre_counter, key=lambda g: (-genre_counter[g], g))
    genre_to_category_id = {g: idx + 1 for idx, g in enumerate(genre_order)}
    categories = [
        (genre_to_category_id[g], GENRE_ZH.get(g, g), g, genre_counter[g]) for g in genre_order
    ]

    # ------------------------------------------------------------------ positive stats per movie/user
    positive_ratings = [(u, m) for (u, m, r, _) in ratings if r >= 4]
    positive_count_by_movie: Counter = Counter(m for _, m in positive_ratings)
    rating_count_by_movie: Counter = Counter(m for _, m, _, _ in ratings)

    # ------------------------------------------------------------------ videos
    video_rows = []
    video_ids = sorted(mid for mid, _, _ in movies)
    video_cat: Dict[int, int] = {}
    video_tags: Dict[int, List[str]] = {}
    video_author: Dict[int, int] = {}
    video_duration: Dict[int, int] = {}
    video_play: Dict[int, int] = {}
    for mid, title, genres in sorted(movies, key=lambda x: x[0]):
        if not genres:
            raise SystemExit(f"movie {mid} has no genre")
        primary_genre = genres[0]
        cat_id = genre_to_category_id[primary_genre]
        zh_genres = [GENRE_ZH.get(g, g) for g in genres]
        vibe = VIBE_TAGS[int(stable_unit(args.seed, "vibe", mid) * len(VIBE_TAGS)) % len(VIBE_TAGS)]
        tags = zh_genres + [vibe]
        duration = 45 + int(stable_unit(args.seed, "duration", mid) * 540)
        author_slot = int(stable_unit(args.seed, "author", mid) * AUTHORS_PER_CATEGORY)
        author_id = 1 + (cat_id - 1) * AUTHORS_PER_CATEGORY + author_slot
        author_name = f"创作者{author_id:03d}"
        status = 0 if stable_unit(args.seed, "offline", mid) < 0.02 else 1
        blacklisted = 1 if stable_unit(args.seed, "blacklist", mid) < 0.01 else 0
        publish_u = stable_unit(args.seed, "publish", mid)
        if publish_u < 0.10:
            age_days = stable_unit(args.seed, "publish-new", mid) * args.new_window_days
        else:
            age_days = args.new_window_days + (publish_u - 0.10) / 0.90 * (730 - args.new_window_days)
        publish_time = ref_ts - int(age_days * 86400) - 60
        pos = positive_count_by_movie.get(mid, 0)
        total = rating_count_by_movie.get(mid, 0)
        play_count = int((pos + 0.35 * total) * (15 + 185 * stable_unit(args.seed, "plays", mid))) + 50
        like_count = int(play_count * (0.04 + 0.18 * stable_unit(args.seed, "likes", mid)))
        cover_url = f"/covers/{mid}.svg"
        video_rows.append(
            (
                mid,
                title,
                cat_id,
                "|".join(tags),
                duration,
                author_id,
                author_name,
                cover_url,
                play_count,
                like_count,
                status,
                blacklisted,
                publish_time,
                publish_time,
            )
        )
        video_cat[mid] = cat_id
        video_tags[mid] = tags
        video_author[mid] = author_id
        video_duration[mid] = duration
        video_play[mid] = play_count

    # ------------------------------------------------------------------ users (profile tags = top-3 categories from positive history)
    # Rating-weighted category counts: rating 5 -> 2, rating 4 -> 1.
    rating_weight_by_user_cat: Dict[int, Counter] = defaultdict(Counter)
    for u, m, r, _ in ratings:
        if r >= 4:
            rating_weight_by_user_cat[u][video_cat[m]] += 2 if r == 5 else 1
    cat_name = {cid: name for cid, name, _, _ in categories}
    final_user_rows = []
    for uid, gender, age, occupation, _zip in sorted(users, key=lambda x: x[0]):
        weighted = rating_weight_by_user_cat.get(uid, Counter())
        top_cats = sorted(weighted.items(), key=lambda kv: (-kv[1], cat_name[kv[0]]))[:3]
        tags = "|".join(cat_name[c] for c, _ in top_cats)
        created = ref_ts - int((180 + 730 * stable_unit(args.seed, "user-created", uid)) * 86400)
        final_user_rows.append((uid, f"影迷{uid:04d}", gender, age, occupation, tags, created))

    # ------------------------------------------------------------------ actions: per-user synthetic replay timeline
    ratings_by_user: Dict[int, List[Tuple[int, int, int]]] = defaultdict(list)
    for u, m, r, ts in ratings:
        ratings_by_user[u].append((ts, m, r))
    action_step = args.action_spacing_hours * 3600
    action_rows = []
    recent_cutoff = ref_ts - args.recent_window_days * 86400
    hot_score: Dict[int, float] = defaultdict(float)
    hot_actions: Counter = Counter()
    actions_last_window = 0
    positives_last_window = 0
    watched_types = {3, 4, 5, 6, 7}
    recent_watched_by_user: Dict[int, int] = {}
    for uid in sorted(ratings_by_user):
        seq = sorted(ratings_by_user[uid], key=lambda x: (x[0], x[1]))
        # deterministic per-user offset in [0, 24h): latest action is 0-24h before reference time
        offset_sec = ((uid * 37) % 24) * 3600 + ((uid * 13) % 60) * 60
        n = len(seq)
        watched_here = 0
        device = ["web", "ios", "android"][uid % 3]
        for idx, (_orig_ts, mid, rating) in enumerate(seq):
            new_ts = ref_ts - offset_sec - (n - 1 - idx) * action_step
            action_type = ACTION_BY_RATING[rating]
            dur = video_duration[mid]
            if action_type >= 5:
                play_dur = dur
            elif action_type == 4:
                play_dur = dur
            elif action_type == 3:
                play_dur = max(1, int(dur * (0.25 + 0.6 * stable_unit(args.seed, "playdur", uid, mid))))
            else:
                play_dur = 0
            action_rows.append(
                (uid, mid, action_type, rating, play_dur, "home", device, "seed", new_ts)
            )
            if new_ts >= recent_cutoff:
                actions_last_window += 1
                if rating >= 4:
                    positives_last_window += 1
                hot_score[mid] += ACTION_WEIGHTS[action_type]
                hot_actions[mid] += 1
                if action_type in watched_types:
                    watched_here += 1
        recent_watched_by_user[uid] = watched_here

    # ------------------------------------------------------------------ itemcf
    positive_items_by_user: Dict[int, List[int]] = {}
    for uid, seq in ratings_by_user.items():
        ordered = sorted(seq, key=lambda x: (x[0], x[1]))
        pos = [m for ts, m, r in ordered if r >= 4]
        if pos:
            positive_items_by_user[uid] = pos
    sim_pairs, itemcf_stats = build_itemcf(positive_items_by_user, video_ids, args, reference_time)

    # ------------------------------------------------------------------ hot list (last N days weighted)
    hot_ranked = sorted(
        hot_score.items(), key=lambda kv: (-kv[1], -hot_actions[kv[0]], kv[0])
    )[: args.hot_limit]
    hot_rows = [(idx + 1, vid, round(score, 4)) for idx, (vid, score) in enumerate(hot_ranked)]

    # ------------------------------------------------------------------ write CSVs
    log("Writing CSV files ...")
    write_csv(
        out_dir / "categories.csv",
        ["id", "name", "source_genre", "movie_count"],
        categories,
    )
    write_csv(
        out_dir / "users.csv",
        ["id", "username", "gender", "age", "occupation", "tags", "create_time"],
        final_user_rows,
    )
    write_csv(
        out_dir / "videos.csv",
        [
            "id", "title", "category_id", "tags", "duration_sec", "author_id", "author_name",
            "cover_url", "play_count", "like_count", "status", "blacklisted", "publish_time",
            "create_time",
        ],
        video_rows,
    )
    write_csv(
        out_dir / "user_actions.csv",
        ["user_id", "video_id", "action_type", "rating", "play_duration_sec", "scene", "device", "origin", "create_time"],
        action_rows,
    )
    write_csv(
        out_dir / "item_similarity.csv",
        ["item_id", "similar_item_id", "score", "cooccur"],
        sim_pairs,
    )
    write_csv(out_dir / "hot_videos.csv", ["rank_no", "video_id", "score"], hot_rows)

    # ------------------------------------------------------------------ manifest
    status_counts = Counter(r[10] for r in video_rows)
    blacklisted_count = sum(r[11] for r in video_rows)
    new_window_start = ref_ts - args.new_window_days * 86400
    new_available = sum(
        1 for r in video_rows if r[12] >= new_window_start and r[10] == 1 and r[11] == 0
    )
    files_meta = {}
    for name in [
        "categories.csv", "users.csv", "videos.csv", "user_actions.csv",
        "item_similarity.csv", "hot_videos.csv",
    ]:
        p = out_dir / name
        files_meta[name] = {"bytes": p.stat().st_size, "sha256": sha256_file(p), "rows": None}
    files_meta["categories.csv"]["rows"] = len(categories)
    files_meta["users.csv"]["rows"] = len(final_user_rows)
    files_meta["videos.csv"]["rows"] = len(video_rows)
    files_meta["user_actions.csv"]["rows"] = len(action_rows)
    files_meta["item_similarity.csv"]["rows"] = len(sim_pairs)
    files_meta["hot_videos.csv"]["rows"] = len(hot_rows)

    manifest = {
        "schemaVersion": 1,
        "generator": "scripts/prepare_data.py",
        "seed": args.seed,
        "referenceTime": iso_utc(reference_time),
        "referenceEpochSeconds": ref_ts,
        "dataset": {
            "name": "MovieLens 1M (ml-1m)",
            "source": "GroupLens Research, https://grouplens.org/datasets/movielens/1m/",
            "note": "Raw ratings/users/movies are NOT committed. Movie facts are real; timestamps and video metadata are synthetic (see timeModel / metadataSynthesis).",
            "rawCounts": {"users": len(users), "movies": len(movies), "ratings": len(ratings)},
        },
        "counts": {
            "categories": len(categories),
            "users": len(final_user_rows),
            "videos": len(video_rows),
            "offlineVideos": status_counts.get(0, 0),
            "blacklistedVideos": blacklisted_count,
            "actions": len(action_rows),
            "positiveRatings": len(positive_ratings),
            "itemSimilarityPairs": len(sim_pairs),
            "hotVideos": len(hot_rows),
            "newWindowAvailableVideos": new_available,
            "actionsInRecentWindow": actions_last_window,
            "positivesInRecentWindow": positives_last_window,
        },
        "timeModel": {
            "type": "per-user synthetic replay timeline (order preserved, original timestamps discarded)",
            "actionSpacingHours": args.action_spacing_hours,
            "maxOffsetHours": 24,
            "recentWindowDays": args.recent_window_days,
            "explanation": "For each user, sorted actions are placed 12h apart; the latest action is 0-24h before referenceTime. Last 7d therefore contains each user's latest ~12-14 actions.",
            "meanRecentWatchedActionsPerUser": round(
                sum(recent_watched_by_user.values()) / max(1, len(recent_watched_by_user)), 2
            ),
        },
        "metadataSynthesis": {
            "seed": args.seed,
            "category": "first MovieLens genre (Chinese label)",
            "tags": "all MovieLens genres (Chinese) + one deterministic vibe tag",
            "vibeTags": VIBE_TAGS,
            "author": f"category-specific author pool, {AUTHORS_PER_CATEGORY} per category; authorId=1+(categoryId-1)*7+slot",
            "durationSec": "45..584 deterministic hash",
            "publishTime": "10% within newWindowDays before referenceTime, rest uniformly in 14..730 days before",
            "offlineRate": 0.02,
            "blacklistRate": 0.01,
            "playCount": "(positiveRatings + 0.35*ratingCount) * (15..200) + 50",
            "ratingToAction": {str(k): v for k, v in ACTION_BY_RATING.items()},
            "actionWeights": {str(k): v for k, v in ACTION_WEIGHTS.items()},
            "watchedActionTypes": [3, 4, 5, 6, 7],
        },
        "itemcf": {
            "type": "item-item cosine similarity on binary positive feedback (rating >= 4)",
            "userHistoryLimit": args.itemcf_user_history,
            "topK": args.itemcf_topk,
            "minCooccurrence": args.itemcf_min_cooccur,
            "minScore": args.itemcf_min_sim,
            "usersWithHistory": itemcf_stats["usersWithHistory"],
            "itemsWithNeighbours": itemcf_stats["itemsWithNeighbours"],
            "avgNeighboursPerItem": itemcf_stats["avgNeighboursPerItem"],
        },
        "hot": {
            "windowDays": args.recent_window_days,
            "limit": args.hot_limit,
            "weights": {str(k): v for k, v in ACTION_WEIGHTS.items()},
            "score": "sum of action weights in [referenceTime - window, referenceTime]",
            "topVideoIds": [int(vid) for _, vid, _ in hot_rows[:10]],
        },
        "newContentWindowDays": args.new_window_days,
        "files": files_meta,
        "columns": {
            "categories.csv": ["id", "name", "source_genre", "movie_count"],
            "users.csv": ["id", "username", "gender", "age", "occupation", "tags", "create_time"],
            "videos.csv": [
                "id", "title", "category_id", "tags", "duration_sec", "author_id", "author_name",
                "cover_url", "play_count", "like_count", "status", "blacklisted", "publish_time",
                "create_time",
            ],
            "user_actions.csv": [
                "user_id", "video_id", "action_type", "rating", "play_duration_sec", "scene",
                "device", "origin", "create_time",
            ],
            "item_similarity.csv": ["item_id", "similar_item_id", "score", "cooccur"],
            "hot_videos.csv": ["rank_no", "video_id", "score"],
        },
    }
    manifest_path = out_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    elapsed = round(time.time() - started, 2)
    log("Wrote manifest.json")
    log(
        f"Counts: users={len(final_user_rows)} videos={len(video_rows)} actions={len(action_rows)} "
        f"itemcfPairs={len(sim_pairs)} hot={len(hot_rows)} newAvailable={new_available}"
    )
    log(
        f"Recent window: actions={actions_last_window} positives={positives_last_window} "
        f"meanWatchedPerUser={manifest['timeModel']['meanRecentWatchedActionsPerUser']}"
    )
    log(f"Done in {elapsed}s -> {out_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
