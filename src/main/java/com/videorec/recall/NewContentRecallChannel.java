package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * New-content recall. Candidates are available videos published inside the last
 * {@code new-content.window-days}. Score = freshnessWeight × linear freshness + popularityWeight ×
 * playCount/maxPlayCount. The configured weights (0.42 / 0.18) cap the top new score around 0.6,
 * below the 1.0 ceiling of the other channels: new content enters the pool through its 10% quota
 * without automatically outranking strong hot / CF / tag candidates. See docs/RESULTS.md for the
 * 200-user offline tuning run behind these weights.
 */
@Component
public class NewContentRecallChannel implements RecallChannel {

    private final InMemoryStore store;
    private final VideoRecProperties properties;

    public NewContentRecallChannel(InMemoryStore store, VideoRecProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "new";
    }

    @Override
    public List<Candidate> recall(RecallRequest request) {
        VideoRecProperties.NewContent cfg = properties.getNewContent();
        long windowSeconds = cfg.getWindowDays() * 86_400L;
        long cutoff = request.nowEpochSec() - windowSeconds;
        long maxPlay = store.maxPlayCount();

        List<Candidate> scored = new ArrayList<>();
        for (Video video : store.allVideos()) {
            if (!video.available() || video.publishTime() < cutoff) {
                continue;
            }
            double ageSeconds = Math.max(0, request.nowEpochSec() - video.publishTime());
            double freshness = Math.max(0.0, Math.min(1.0, 1.0 - ageSeconds / (double) windowSeconds));
            double playNorm = maxPlay > 0 ? video.playCount() / (double) maxPlay : 0.0;
            double score = cfg.getFreshnessWeight() * freshness + cfg.getPopularityWeight() * playNorm;
            long ageDays = Math.max(0, (long) (ageSeconds / 86_400.0));
            scored.add(new Candidate(video.id(), score, "新内容 · 上架 " + ageDays + " 天"));
        }
        scored.sort(Comparator.<Candidate>comparingDouble(c -> -c.score()).thenComparingLong(Candidate::videoId));
        int limit = Math.min(properties.getRecall().getPoolSize(), scored.size());
        return new ArrayList<>(scored.subList(0, limit));
    }
}
