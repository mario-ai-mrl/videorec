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

中文学习说明（只加注释，不改行为）：
    这是「离线数据准备」脚本：把 MovieLens 1M 的 3 张 .dat 表变成应用启动时用 H2 CSVREAD 导入的
    6 张 CSV + manifest.json。它不在请求路径上，但决定了推荐系统能看到的全部数据。读代码时抓住
    四条主线：
      1) **时间线是合成的**：MovieLens 的原始时间戳在 2000-2003 年；如果直接用，「近 7 天热门」
         「近 7 天已看」「14 天新内容」都会是空的。脚本保留每个用户评分的原始先后顺序，但把
         「最新一条」重放到 reference-time 前 0–24 小时，相邻动作间隔 12 小时（--action-spacing-hours）。
         所以「用户行为时间」是合成的，影片标题/评分/用户属性是真实的——这在 README/manifest 里
         都标明。为什么用 reference-time 而不是 datetime.now()？为了可复现：同一 --reference-time
         输出逐字节相同（6 个 CSV 的 sha256 都写进 manifest.json）。
      2) **确定性**：所有合成字段用 `stable_unit(seed, ...)` = sha256 前 8 字节 / 2^64，而不是
         Python 内置 hash()（每个进程随机加盐）或 random/clock。排序遇到并列都用明确的第二键
         （如 (-score, -actions, item_id)），保证跨机器、跨次运行同结果。
      3) **ItemCF 是离线算的**：positive = rating>=4；只取每人最近 80 条正反馈；构造 用户×影片 的
         二值矩阵 X；共现 C = X^T X；余弦 sim = C / sqrt(count_i*count_j)；过滤共现<5 和 sim<0.05；
         每个 item 保留 top-40 邻居（分数降序、item id 升序），对角线清零。Java 侧只查这张表。
      4) **热门榜**：只看最近 7 天的行为，按动作权重求和（action weights 与 Java `ActionType`
         的权重**手工同步**——改一处要改两处！），取 top 200 并记 rank_no（1 最好）。
    还有几个容易忽略的细节：`--out-dir` 默认在项目 `.local/`（gitignored）；原始 .dat 只读不复制；
    评分 → 动作的映射在 ACTION_BY_RATING，与 ActionType 一致；作者池/类目/时长/播放量等合成元数据
    都集中在「videos」和「users」两段，manifest.metadataSynthesis 会原样记录参数。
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
#
# 中文：这些常量必须与 Java 端保持一致，是「跨语言共享约定」而不是脚本内部细节：
#   ACTION_BY_RATING: rating 5/4/3/2/1 → action 5(like)/4(finish)/3(play)/2(click)/1(expose)
#   ACTION_WEIGHTS  : 不同动作对「热门分 / 标签偏好 / ItemCF 种子权重」的贡献强度；
#                     与 Java `com.videorec.domain.ActionType.weight()` 手动同步（改一处必须改另一处，
#                     目前没有自动校验）。
#   GENRE_ZH        : MovieLens 英文类型 → 中文类目名；类目 id 按「影片数降序、英文名升序」分配，
#                     所以 1=剧情(Drama) 等是数据驱动的，不是写死的。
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
    """Deterministic uniform [0,1) derived from sha256(seed|part|...).

    中文：为什么不用 random？因为要「同一输入 → 同输出」并且不依赖调用顺序（每个字段可以独立
    重算：vibe/duration/author/publish/plays...）。把 seed 与语义 key 用 '|' 拼起来做 sha256，
    取前 8 字节当大端整数再除以 2^64，就得到 [0,1) 的伪随机数。它不是密码学随机，也不需要
    不可预测——只要求稳定、均匀、无进程内状态。注意 Python 的 hash() 每次启动会加盐，绝不能用。
    """
    material = "|".join([str(seed), *[str(p) for p in parts]]).encode("utf-8")
    digest = hashlib.sha256(material).digest()
    return int.from_bytes(digest[:8], "big") / float(2**64)


def sha256_file(path: Path) -> str:
    # 1MB 分块读，避免大文件（user_actions.csv 约 50MB）一次性进内存；hexdigest 写入 manifest。
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_reference_time(raw: str | None) -> datetime:
    # --reference-time 是「演示世界的 now」：不给就用当前 UTC 整点（同样为了可复现：同一小时内
    # 重跑一致）。支持 'Z' 或带偏移的 ISO 字符串；没有 tzinfo 的按 UTC 处理；统一转 UTC。
    # 之后所有时间戳（publish/create/action）都以它为基准换算成 epoch 秒。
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
    # MovieLens .dat 是 latin-1 编码、字段用 '::' 分隔（不是标准 CSV，不能直接 csv.reader）。
    # read_* 对每行做结构校验：字段数不对立刻 SystemExit（带行号），避免坏数据静默污染。
    # 注意 movies.dat 的 title 本身可能含逗号/括号/重音字符，split('::') 是安全的。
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
    # 返回 (uid, gender, age, occupation, zipcode)；zipcode 保留未用（原始字段完整性）。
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
    # 返回 (uid, movie_id, rating 1..5, original ts)；原始 ts 只用于排序以恢复用户观看顺序，
    # 后面的时间线会整体重放到 reference-time 附近（见 main 的 actions 段）。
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
    """CSV writer that keeps the header line and writes Unix newlines (deterministic).

    中文：`newline=""` + `lineterminator="\n"` 是为了在 Windows 上也写出与 Linux 完全相同的
    **LF** 字节流（默认 csv writer 用 \r\n，open 的 newline 转换还可能再翻倍），这样 sha256 才
    能跨平台一致。`quoting=csv.QUOTE_MINIMAL` 只在标题含逗号/引号/换行时加引号；H2 的 CSVREAD
    能正确解析带引号的字段。`rows` 是实际写出的数据行数（不含表头），manifest 的 rows 就取它。
    """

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
    # 用 try/finally 保证即使生成器中途抛错也会关闭文件（避免保留半截文件又没 close）。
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
    """Item-item cosine similarity from the users' last <=N positive items.

    中文：这是典型的「隐式反馈 ItemCF」离线计算，步骤与数学含义：
      * 只取 rating>=4 的正反馈，每人最多最近 80 条（`[-args.itemcf_user_history:]`）：越早的
        兴趣越可能过时，也控制矩阵规模。
      * X 是 (用户 × 影片) 二值矩阵；同一用户同一影片只算一次（sum_duplicates + data[:]=1）。
      * 共现 C = X^T X：C[i,j] = 同时喜欢 i 和 j 的用户数。注意它对热门影片天然偏高，所以除以
        sqrt(count_i * count_j) 做余弦归一化（θ 角相似，不受流行度绝对量影响，但流行度仍会影响
        共现分母）。
      * 两个阈值：共现 <5 的边丢掉（小样本噪声），sim <0.05 的边丢掉；对角线（自己和自己的
        sim=1）清零，否则每个 item 最相似的是它自己。
      * 每个 item 只留 top-K 邻居：先用 np.argpartition 粗筛 O(n)，再对候选 lexsort 精排
        （主键 -score、次键 item id，保证并列稳定）；只输出 score>0 的对。
    返回的 pairs 是双向的：若 i 的邻居含 j，则 (i,j) 会写入；j 的邻居通常也含 i，所以近似成对
    出现（但不保证完全对称，因为 top-K 截断和阈值可能在两边结果不同）。表 item_similarity
    的复合主键是 (item_id, similar_item_id)。
    """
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

    # 用 scipy.sparse 构造 CSR：nnz 约 57 万，稠密矩阵 6040×3883 的 float32 要 ~94MB，
    # 稀疏乘 X^T X 更快。X.data[:] = 1.0 把「重复出现」归一为二值（隐式反馈没有次数强度）。
    data = np.ones(len(rows), dtype=np.float32)
    x = sparse.csr_matrix((data, (rows, cols)), shape=(n_users, n_items))
    x.sum_duplicates()
    x.data[:] = 1.0  # binary implicit feedback: duplicates count once
    log(f"ItemCF matrix: users={n_users}, items={n_items}, nnz={int(x.nnz)}; computing X^T X ...")

    # X^T X 得到 3883×3883 稠密共现矩阵（~60MB float32；本项目规模可接受）。np.rint 去掉浮点
    # 累加误差再转 int32，便于后续阈值比较与输出 cooccur 列。
    cooccur = (x.T @ x).toarray()
    cooccur = np.rint(cooccur).astype(np.int32)
    # counts[i] = 喜欢过 i 的用户数；denom = sqrt(counts_i * counts_j) 是余弦分母；
    # max(denom, 1e-9) 防止除零（理论上 counts 不会 0，但让数值路径安全）。
    counts = np.asarray(x.sum(axis=0)).ravel().astype(np.float32)
    denom = np.sqrt(np.outer(counts, counts))
    sim = cooccur.astype(np.float32) / np.maximum(denom, np.float32(1e-9))
    np.fill_diagonal(sim, 0.0)
    below_min = cooccur < args.itemcf_min_cooccur
    sim[below_min] = 0.0
    sim[sim < args.itemcf_min_sim] = 0.0
    del below_min

    # 逐 item 取 top-K。`np.argpartition(row[candidates], -K)[-K:]` 只保证「第 K 大」位置正确，
    # 不保证顺序；之后 np.lexsort((candidates, -row[candidates])) 按 score 降序、id 升序排。
    # score 四舍五入到 4 位后若变 0 就跳过（避免写出虽然原值 >0 但显示为 0 的无效边）。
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
    # 默认路径：脚本位于 videorec/scripts/，输入默认取「工作区根/.tmp-dataset/ml-1m」（只读），
    # 输出默认取「videorec/.local」（gitignored）。所以从任意目录运行都能找到默认位置；
    # 但 .local 的 DB 路径仍建议显式传 --videorec.data-dir 或使用项目目录下默认 .local。
    # 所有可调参数都有默认值，默认值就是 docs/RESULTS.md 所用的那一组。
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
    # 类目 = MovieLens 主类型（genres[0]）；类别 id 按「出现影片数降序、英文名升序」分配，
    # 保证稳定。categories.csv 会输出英文原类型 source_genre 与影片数 movie_count，
    # 而应用主要用 id/name（中文）。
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
    # 注意这里“正反馈”定义 = rating >= 4（与 Java 的 ActionType.POSITIVE 相同）。
    # positive_count_by_movie 与 rating_count_by_movie 用来合成 play_count（见下）。
    positive_ratings = [(u, m) for (u, m, r, _) in ratings if r >= 4]
    positive_count_by_movie: Counter = Counter(m for _, m in positive_ratings)
    rating_count_by_movie: Counter = Counter(m for _, m, _, _ in ratings)

    # ------------------------------------------------------------------ videos
    # 每部影片合成：主类目 category_id、标签（全部原文类型的中文 + 一个 vibe 标签）、
    # 作者（每个类目 7 个作者，authorId = 1+(cat-1)*7+slot，所以作者 id 与类目绑定）、
    # 时长 45..584s、发布时刻（10% 落在近 14 天 → 新内容通道有料；其余均匀 14..730 天）、
    # 2% 下架(status=0)、1% 黑名单(blacklisted=1) → 让「不可推」过滤不是摆设。
    # play_count 由「正反馈数 + 0.35×评分数」乘以确定性系数再 +50；like_count 是 play 的比例。
    # publish_time 与 create_time 这里取同一个值（导入时 create_time 也是这个）。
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
    # 用户 tags 是「按评分加权后 top-3 类目」的中文名；它只做画像展示（本 MVP 的 tag 召回
    # 实际读的是行为历史，不读 user.tags）。username 用「影迷0001」这样的合成名，真名不复制。
    # create_time 是合成注册时间（180..910 天前）。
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
    # 关键的时间模型：对每个用户，把它所有评分按 (原始时间, 影片id) 排序；重放后的最新一条
    # 落在 reference-time 前 0..24 小时（由 uid 算的固定 offset），向前每 12 小时一条。
    # 这样「近 7 天」窗口内每个用户都有最近约 12–14 条动作（manifest.meanRecentWatchedActionsPerUser
    # ≈ 11.28），近 7 天热门榜和新内容窗口才有数据可用。
    # rating → action_type 用 ACTION_BY_RATING；play_duration：like/finish=整片时长，
    # play=25%..85%，click/expose=0 秒。device 按 uid%3 分配（web/ios/android），scene 固定 home。
    # origin='seed' 标记这是离线种子行为（上报接口写的行会是 origin='report'）。
    # 只有落在 recent_cutoff 之后的动作才计入 hot（热门榜按动作权重加权）与「近 7 天已看」。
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
    # positive_items_by_user 只保留 rating>=4 的影片（按原始时间有序）；build_itemcf 内部再截
    # 最近 80 条/人。注意这里传的是原始正反馈全集，而 build_itemcf 的截断才决定实际用哪些。
    positive_items_by_user: Dict[int, List[int]] = {}
    for uid, seq in ratings_by_user.items():
        ordered = sorted(seq, key=lambda x: (x[0], x[1]))
        pos = [m for ts, m, r in ordered if r >= 4]
        if pos:
            positive_items_by_user[uid] = pos
    sim_pairs, itemcf_stats = build_itemcf(positive_items_by_user, video_ids, args, reference_time)

    # ------------------------------------------------------------------ hot list (last N days weighted)
    # 排序：hot_score 降序 → 动作次数降序 → 影片 id 升序（前两者相同则 id 小的在前，确定性）。
    # 只取 top --hot-limit（默认 200）写 hot_videos.csv，rank_no 从 1 开始。
    hot_ranked = sorted(
        hot_score.items(), key=lambda kv: (-kv[1], -hot_actions[kv[0]], kv[0])
    )[: args.hot_limit]
    hot_rows = [(idx + 1, vid, round(score, 4)) for idx, (vid, score) in enumerate(hot_ranked)]

    # ------------------------------------------------------------------ write CSVs
    # 写盘顺序固定：categories → users → videos → user_actions → item_similarity → hot_videos。
    # 表头必须与 Java 的 DataBootstrap / schema.sql 以及 H2 CSVREAD 的列名（大写）相对应；
    # 列顺序也用于 `CAST("COL" AS ...)`，不要随意重排。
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
    # manifest.json 是「这份数据集的身份证」：seed、referenceTime（应用据此设定演示时钟）、
    # 数据计数（DataBootstrap 加载后逐项校验这些数）、每个 CSV 的 sha256/bytes/rows、列定义、
    # 元数据合成规则与时间模型说明。DataBootstrap 发现 manifest 的 referenceEpochSeconds 与
    # 当前数据库已加载的不一致时会拒绝启动（要求清库或换 data-dir），避免「一半旧库+一半新数据」。
    # 新增输出文件/字段时记得同步 schema / README / manifest 校验。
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
        # schemaVersion 目前固定 1；修改 manifest 结构（增删必需字段）时需同步 DataBootstrap 的
        # 解析逻辑（它有 requireNonNull 风格校验）并在 README 说明。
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
            # 为什么 timeModel 要写进 manifest：结果数字（如 7 天窗口行为数）依赖它；把规则随数据
            # 一起落盘，报告/复验者才能知道「7 天」到底是按什么时间线算的。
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
            # 记录所有合成规则与参数；注意 publishTime 的 10% 是「按影片」比例，不是精确到每类目。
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
    # 最后的摘要日志仅用于人读；统计数字以 manifest.counts 与 docs/RESULTS.md 为准。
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
