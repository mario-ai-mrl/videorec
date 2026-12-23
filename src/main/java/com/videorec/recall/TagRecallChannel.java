package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.ActionType;
import com.videorec.domain.Video;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tag / category affinity recall. Builds a weighted tag preference vector from the user's last
 * {@code historyLimit} positive actions (action strength × {@code historyDecay^rank}), keeps the
 * top {@code topTags} tags, then scores every available video by the summed preference of the tags
 * it carries. Categories are represented as tags too (the first tag of a video is its category
 * genre), so this covers both "类目" and "标签".
 */
@Component
public class TagRecallChannel implements RecallChannel {

    private final InMemoryStore store;
    private final VideoRecProperties properties;

    public TagRecallChannel(InMemoryStore store, VideoRecProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "tag";
    }

    @Override
    public List<Candidate> recall(RecallRequest request) {
        List<RecallRequest.PositiveAction> positives = request.positives();
        if (positives == null || positives.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.Tag cfg = properties.getTag();
        int n = Math.min(cfg.getHistoryLimit(), positives.size());
        Map<String, Double> preferences = new HashMap<>();
        for (int i = 0; i < n; i++) {
            RecallRequest.PositiveAction action = positives.get(i);
            double weight = ActionType.weight(action.actionType()) * Math.pow(cfg.getHistoryDecay(), i);
            if (weight <= 0) {
                continue;
            }
            Video video = store.video(action.videoId());
            if (video == null) {
                continue;
            }
            for (String tag : video.tags()) {
                preferences.merge(tag, weight, Double::sum);
            }
        }
        if (preferences.isEmpty()) {
            return List.of();
        }
        List<Map.Entry<String, Double>> tagOrder = new ArrayList<>(preferences.entrySet());
        tagOrder.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(e -> -e.getValue())
                .thenComparing(Map.Entry::getKey));
        int topTagCount = Math.min(cfg.getTopTags(), tagOrder.size());
        Map<String, Double> topPreferences = new HashMap<>();
        for (int i = 0; i < topTagCount; i++) {
            topPreferences.put(tagOrder.get(i).getKey(), tagOrder.get(i).getValue());
        }

        List<Scored> scored = new ArrayList<>();
        for (Video video : store.allVideos()) {
            if (!video.available()) {
                continue;
            }
            double score = 0.0;
            List<String> matched = new ArrayList<>(2);
            for (String tag : video.tags()) {
                Double preference = topPreferences.get(tag);
                if (preference != null) {
                    score += preference;
                    matched.add(tag);
                }
            }
            if (score > 0) {
                scored.add(new Scored(video.id(), score, matched));
            }
        }
        if (scored.isEmpty()) {
            return List.of();
        }
        scored.sort(Comparator.<Scored>comparingDouble(s -> -s.score()).thenComparingLong(s -> s.videoId()));
        double topScore = scored.get(0).score();
        int limit = Math.min(properties.getRecall().getPoolSize(), scored.size());
        List<Candidate> candidates = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Scored s = scored.get(i);
            String tagText = String.join("、", s.matched().subList(0, Math.min(2, s.matched().size())));
            candidates.add(new Candidate(s.videoId(), topScore > 0 ? s.score() / topScore : 0.0,
                    "匹配你的偏好标签：" + tagText));
        }
        return candidates;
    }

    private record Scored(long videoId, double score, List<String> matched) {
    }
}
