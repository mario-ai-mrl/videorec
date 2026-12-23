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

    /** Loads the read model if it has not been loaded yet. Safe to call from request threads. */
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

            Map<Long, List<Similarity>> sim = new HashMap<>();
            jdbc.query("SELECT item_id, similar_item_id, score FROM item_similarity "
                            + "ORDER BY item_id, score DESC, similar_item_id",
                    rs -> {
                        long itemId = rs.getLong("item_id");
                        long similarId = rs.getLong("similar_item_id");
                        if (byId.containsKey(itemId) && byId.containsKey(similarId)) {
                            sim.computeIfAbsent(itemId, k -> new ArrayList<>())
                                    .add(new Similarity(similarId, rs.getDouble("score")));
                        }
                    });
            Map<Long, List<Similarity>> immutableSim = new HashMap<>();
            for (Map.Entry<Long, List<Similarity>> e : sim.entrySet()) {
                immutableSim.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
            }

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
