package com.videorec.service;

import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import com.videorec.support.Titles;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hot-list fallback. Order: the offline hot list (Top 200) first, then - only if the hot list cannot
 * fill {@code count} after filtering - other available videos by playCount desc, id asc. Both passes
 * try to exclude the 7-day watched set first; if that still cannot fill {@code count} (for example a
 * user who watched everything), the same two passes are repeated without the watched filter so the
 * fallback always returns content while the catalog has available videos.
 *
 * <p>Fallback items still obey the safety rules: offline / blacklisted videos are never returned and
 * duplicated titles (case/whitespace-insensitive) are shown once. Called for missing users, users
 * without positive history, recall timeout / error and when rerank leaves nothing.</p>
 */
@Service
public class FallbackService {

    public record FallbackItem(Video video, double score, String reason) {
    }

    private final InMemoryStore store;

    public FallbackService(InMemoryStore store) {
        this.store = store;
    }

    public List<FallbackItem> fallback(Set<Long> watched, int count) {
        if (count <= 0) {
            return List.of();
        }
        Set<Long> excluded = watched == null ? Set.of() : watched;
        Set<Long> picked = new HashSet<>();
        Set<String> seenTitles = new HashSet<>();
        List<FallbackItem> result = new ArrayList<>(Math.min(count, 64));

        double maxHot = store.maxHotScore();
        long maxPlay = store.maxPlayCount();
        for (InMemoryStore.HotEntry entry : store.hotEntries()) {
            if (result.size() >= count) {
                break;
            }
            Video video = store.video(entry.videoId());
            if (video == null || !video.available() || excluded.contains(video.id()) || picked.contains(video.id())) {
                continue;
            }
            if (!seenTitles.add(Titles.normalize(video.title()))) {
                continue;
            }
            picked.add(video.id());
            double score = maxHot > 0 ? entry.score() / maxHot : 0.0;
            result.add(new FallbackItem(video, score, "热门兜底 · 第" + entry.rankNo() + "名"));
        }

        if (result.size() < count) {
            List<Video> rest = new ArrayList<>();
            for (Video video : store.allVideos()) {
                if (video.available() && !excluded.contains(video.id()) && !picked.contains(video.id())) {
                    rest.add(video);
                }
            }
            rest.sort(Comparator.<Video>comparingLong(v -> -v.playCount()).thenComparingLong(Video::id));
            for (Video video : rest) {
                if (result.size() >= count) {
                    break;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxPlay > 0 ? 0.5 * video.playCount() / maxPlay : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 高播放补位"));
            }
        }

        if (result.size() < count && !excluded.isEmpty()) {
            // Last resort: the user has already watched nearly everything. Availability and title
            // dedupe still hold; only the "recently watched" preference is relaxed so a fallback
            // response is never empty while the catalog has content.
            for (InMemoryStore.HotEntry entry : store.hotEntries()) {
                if (result.size() >= count) {
                    break;
                }
                Video video = store.video(entry.videoId());
                if (video == null || !video.available() || picked.contains(video.id())) {
                    continue;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxHot > 0 ? entry.score() / maxHot : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 已看放宽 · 第" + entry.rankNo() + "名"));
            }
        }
        if (result.size() < count && !excluded.isEmpty()) {
            List<Video> remaining = new ArrayList<>();
            for (Video video : store.allVideos()) {
                if (video.available() && !picked.contains(video.id())) {
                    remaining.add(video);
                }
            }
            remaining.sort(Comparator.<Video>comparingLong(v -> -v.playCount()).thenComparingLong(Video::id));
            for (Video video : remaining) {
                if (result.size() >= count) {
                    break;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxPlay > 0 ? 0.5 * video.playCount() / maxPlay : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 已看放宽 · 高播放补位"));
            }
        }
        return result;
    }
}
