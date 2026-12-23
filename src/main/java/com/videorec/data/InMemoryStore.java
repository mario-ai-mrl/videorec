package com.videorec.data;

import com.videorec.domain.Video;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-process read model for the latency-sensitive part of the pipeline: the video catalog,
 * ItemCF neighbours and the hot list. H2 remains the source of truth and the only durable store;
 * this cache is loaded once after bootstrap (3883 videos / ~80k neighbour rows in the demo) and is
 * the MVP substitute for Redis. Restart the process (or call {@link #ensureLoaded()}) to refresh.
 *
 * <p><b>中文学习说明：</b>推荐读路径要低延迟，所以把“视频目录、ItemCF 邻居、热榜”三块只读数据
 * 整块放进 JVM 内存；H2 仍是真相源与唯一持久化。为什么用“整块不可变快照”而不是 `ConcurrentHashMap`
 * 边用边填？读请求可以无锁、无竞争地取到一致视图，代价是刷新只能重启进程（MVP 取舍；Redis/热更新
 * 是计划项）。注意这个快照<b>不包含</b>用户历史/已看——那两块每次请求实时查 H2，所以行为上报
 * 对下一次推荐立刻生效；而新视频/热榜变化需要重启或改代码刷新。
 *
 * <p>并发要点：{@code loaded} 与几个快照字段都是 {@code volatile}。{@link #ensureLoaded()} 用
 * double-checked locking 懒加载（第一次请求/健康检查触发）：先等 {@link BootstrapState}（避免
 * Spring 在 ApplicationRunner 加载完之前接客），进锁后第二次检查 loaded，全部用局部变量建好，
 * 最后一次性发布字段并写 {@code loaded=true}。volatile 写 + 不可变集合保证读线程看到完整初始化
 * 的内容，不会看到“一半的表”。所有 getter 都先 {@code ensureLoaded()}，调用方不用关心加载时机。</p>
 */
@Component
public class InMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(InMemoryStore.class);

    public record Similarity(long similarItemId, double score) {
    }

    public record HotEntry(int rankNo, long videoId, double score) {
    }

    private final JdbcTemplate jdbc;
    private final BootstrapState bootstrapState;
    // volatile：保证发布/读取的可见性与有序性。快照字段只在 ensureLoaded 的 synchronized 块里写，
    // 写完全部字段后才把 loaded=true；读线程看到 loaded=true 时通过 happens-before 看到全部字段。
    private volatile boolean loaded;
    private volatile List<Video> videos = List.of();
    private volatile Map<Long, Video> videosById = Map.of();
    private volatile Map<Long, List<Similarity>> similarityByItem = Map.of();
    private volatile List<HotEntry> hotEntries = List.of();
    private volatile Map<Long, Double> hotScoreByVideo = Map.of();
    private volatile double maxHotScore;
    private volatile long maxPlayCount;

    public InMemoryStore(JdbcTemplate jdbc, BootstrapState bootstrapState) {
        this.jdbc = jdbc;
        this.bootstrapState = bootstrapState;
    }

    /**
     * 懒加载只读快照（幂等）。可从任意请求线程/健康检查并发调用。
     *
     * <p>中文：第一次调用才查库，之后直接命中 volatile loaded 的快速路径；这也是为什么基准前的
     * 第一次 `/health` 会慢、之后请求很快。加载过程先读类目名字典，再读 video 表，再读 similarity
     * 与 hot；读表期间没有写，所以看到的是一致快照。若加载中抛异常，loaded 保持 false，下次调用
     * 会重试（但 BootstrapState 若已失败会先抛）。</p>
     */
    public void ensureLoaded() {
        if (loaded) {
            return;
        }
        // Spring Boot opens the web connector before ApplicationRunners finish; wait for the seed
        // load to complete so an early request cannot cache a half-populated catalog.
        bootstrapState.awaitReady();
        synchronized (this) {
            if (loaded) {
                return;
            }
            long start = System.nanoTime();

            // 类目名单独查一遍，避免 video 表 JOIN；缺失的 category 用“未知”占位，不让读取失败。
            Map<Long, String> categoryNames = new HashMap<>();
            jdbc.query("SELECT id, name FROM category ORDER BY id",
                    rs -> {
                        categoryNames.put(rs.getLong("id"), rs.getString("name"));
                    });

            List<Video> loadedVideos = new ArrayList<>();
            Map<Long, Video> byId = new LinkedHashMap<>();
            long maxPlay = 0;
            List<Video> rows = jdbc.query(
                    "SELECT id, title, category_id, tags, duration_sec, author_id, author_name, cover_url, "
                            + "play_count, status, blacklisted, publish_time FROM video ORDER BY id",
                    (rs, rowNum) -> {
                        long categoryId = rs.getLong("category_id");
                        String rawTags = rs.getString("tags");
                        List<String> tags = rawTags == null || rawTags.isBlank()
                                ? List.of()
                                : List.of(rawTags.split("\\|"));
                        return new Video(
                                rs.getLong("id"),
                                rs.getString("title"),
                                categoryId,
                                categoryNames.getOrDefault(categoryId, "未知"),
                                tags,
                                rs.getInt("duration_sec"),
                                rs.getLong("author_id"),
                                rs.getString("author_name"),
                                rs.getString("cover_url"),
                                rs.getLong("play_count"),
                                rs.getInt("status"),
                                rs.getInt("blacklisted"),
                                rs.getLong("publish_time"));
                    });
            for (Video v : rows) {
                loadedVideos.add(v);
                byId.put(v.id(), v);
                maxPlay = Math.max(maxPlay, v.playCount());
            }

            // tags 在 CSV 里是 "a|b|c" 字符串，这里拆成 List<String>；空/空白→空列表。
            // 注意视频目录加载当时是“全量在架+下架都读进来”，是否可推由 Video.available() 判断。
            Map<Long, List<Similarity>> sim = new HashMap<>();
            jdbc.query("SELECT item_id, similar_item_id, score FROM item_similarity "
                            + "ORDER BY item_id, score DESC, similar_item_id",
                    rs -> {
                        long itemId = rs.getLong("item_id");
                        long similarId = rs.getLong("similar_item_id");
                        // 只保留两端都在目录里的相似边：数据集里可能有已删视频的邻居，留着只会浪费
                        // 按 item 的查询与候选校验。按 (item_id, score DESC, similar_item_id) 排序，保证
                        // 每个 item 的邻居列表顺序确定。
                        if (byId.containsKey(itemId) && byId.containsKey(similarId)) {
                            sim.computeIfAbsent(itemId, k -> new ArrayList<>())
                                    .add(new Similarity(similarId, rs.getDouble("score")));
                        }
                    });
            Map<Long, List<Similarity>> immutableSim = new HashMap<>();
            for (Map.Entry<Long, List<Similarity>> e : sim.entrySet()) {
                immutableSim.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
            }

            // 热榜只保留目录中存在的 video_id（同样防“热榜引用了不存在的视频”）；maxHot 用于
            // RankingService 的 hotNorm 归一化（hotNorm = score / maxHot）。maxHot=0 时归一化全部为 0。
            List<HotEntry> hot = new ArrayList<>();
            Map<Long, Double> hotScores = new HashMap<>();
            double maxHot = 0;
            jdbc.query("SELECT rank_no, video_id, score FROM hot_video ORDER BY rank_no",
                    rs -> {
                        HotEntry entry = new HotEntry(rs.getInt("rank_no"), rs.getLong("video_id"), rs.getDouble("score"));
                        if (byId.containsKey(entry.videoId())) {
                            hot.add(entry);
                            hotScores.put(entry.videoId(), entry.score());
                        }
                    });
            for (HotEntry h : hot) {
                maxHot = Math.max(maxHot, h.score());
            }

            // 关键：所有字段都算好后才发布；用不可变包装防止调用方意外修改快照。
            this.videos = Collections.unmodifiableList(loadedVideos);
            this.videosById = Collections.unmodifiableMap(byId);
            this.similarityByItem = Collections.unmodifiableMap(immutableSim);
            this.hotEntries = Collections.unmodifiableList(hot);
            this.hotScoreByVideo = Collections.unmodifiableMap(hotScores);
            this.maxHotScore = maxHot;
            this.maxPlayCount = maxPlay;
            this.loaded = true;
            log.info("In-memory read model loaded: {} videos, {} similarity rows, {} hot entries in {} ms",
                    loadedVideos.size(),
                    immutableSim.values().stream().mapToInt(List::size).sum(),
                    hot.size(),
                    Math.round((System.nanoTime() - start) / 1_000_000.0));
        }
    }

    public Video video(long videoId) {
        // 每个 getter 都先确保已加载（首次调用/重启后可见）；之后就是一次 volatile 读 + map 查找。
        ensureLoaded();
        return videosById.get(videoId);
    }

    public List<Video> allVideos() {
        ensureLoaded();
        return videos;
    }

    public List<Similarity> similar(long itemId) {
        ensureLoaded();
        return similarityByItem.getOrDefault(itemId, List.of());
    }

    public List<HotEntry> hotEntries() {
        ensureLoaded();
        return hotEntries;
    }

    public double hotScore(long videoId) {
        ensureLoaded();
        // 不在热榜的视频返回 0.0（RankingService 中 hotNorm 因此为 0）。
        return hotScoreByVideo.getOrDefault(videoId, 0.0);
    }

    public double maxHotScore() {
        ensureLoaded();
        return maxHotScore;
    }

    public long maxPlayCount() {
        ensureLoaded();
        return maxPlayCount;
    }

    /** True when the read model contains no videos (e.g. the app was started before prepare_data.py). */
    public boolean isEmpty() {
        ensureLoaded();
        return videos.isEmpty();
    }
}
