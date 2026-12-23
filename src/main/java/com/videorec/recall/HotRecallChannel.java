package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 7-day hot list produced offline from weighted actions (see scripts/prepare_data.py). Scores are
 * normalised by the top hot score so that the best hot item scores 1.0 for quota fusion.
 */
@Component
public class HotRecallChannel implements RecallChannel {

    private final InMemoryStore store;
    private final VideoRecProperties properties;

    public HotRecallChannel(InMemoryStore store, VideoRecProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "hot";
    }

    @Override
    public List<Candidate> recall(RecallRequest request) {
        int limit = properties.getRecall().getPoolSize();
        double maxScore = store.maxHotScore();
        List<Candidate> candidates = new ArrayList<>();
        for (InMemoryStore.HotEntry entry : store.hotEntries()) {
            if (candidates.size() >= limit) {
                break;
            }
            Video video = store.video(entry.videoId());
            if (video == null || !video.available()) {
                continue;
            }
            double score = maxScore > 0 ? entry.score() / maxScore : 0.0;
            candidates.add(new Candidate(video.id(), score, "近7天全站热门 · 第" + entry.rankNo() + "名"));
        }
        return candidates;
    }
}
