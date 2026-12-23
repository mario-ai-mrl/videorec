package com.videorec.ranking;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import com.videorec.recall.QuotaFuser;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * v1 scoring model: {@code final = recallWeight × recallScore + hotWeight × hotNorm +
 * freshnessWeight × 0.5^(ageDays / halfLife)}.
 *
 * <ul>
 *   <li>recallScore: fused candidate score in [0, 1] (max across sources, see QuotaFuser).</li>
 *   <li>hotNorm: hot-list score normalised by the top hot score (0 when not on the hot list).</li>
 *   <li>freshness: exponential decay from {@code publishTime} with a configurable half-life.</li>
 * </ul>
 *
 * Offline, blacklisted and unknown videos are dropped here. Output is sorted by final score desc,
 * then recall score desc, then hot score desc, then videoId asc (fully deterministic).
 */
@Service
public class RankingService {

    public record Ranked(
            QuotaFuser.FusedCandidate candidate,
            Video video,
            double finalScore,
            double hotNorm,
            double freshness) {
    }

    private final InMemoryStore store;
    private final VideoRecProperties properties;

    public RankingService(InMemoryStore store, VideoRecProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    public List<Ranked> rank(List<QuotaFuser.FusedCandidate> fused, long nowEpochSec) {
        if (fused == null || fused.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.Ranking cfg = properties.getRanking();
        double maxHot = store.maxHotScore();
        double halfLifeSeconds = cfg.getFreshnessHalfLifeDays() * 86_400.0;
        List<Ranked> ranked = new ArrayList<>(fused.size());
        for (QuotaFuser.FusedCandidate candidate : fused) {
            Video video = store.video(candidate.videoId());
            if (video == null || !video.available()) {
                continue;
            }
            double hotNorm = maxHot > 0 ? store.hotScore(video.id()) / maxHot : 0.0;
            double ageSeconds = Math.max(0, nowEpochSec - video.publishTime());
            double freshness = Math.pow(0.5, ageSeconds / halfLifeSeconds);
            double finalScore = cfg.getRecallWeight() * candidate.score()
                    + cfg.getHotWeight() * hotNorm
                    + cfg.getFreshnessWeight() * freshness;
            ranked.add(new Ranked(candidate, video, finalScore, hotNorm, freshness));
        }
        ranked.sort(Comparator.<Ranked>comparingDouble(r -> -r.finalScore())
                .thenComparingDouble(r -> -r.candidate().score())
                .thenComparingDouble(r -> -r.hotNorm())
                .thenComparingLong(r -> r.video().id()));
        return ranked;
    }
}
