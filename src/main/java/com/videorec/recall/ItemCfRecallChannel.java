package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.ActionType;
import com.videorec.domain.Video;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Item-to-item collaborative filtering. Seeds are the newest positive actions, weighted by action
 * strength and recency decay ({@code seedDecay^rank}). Neighbour contributions are summed, seed
 * items are excluded, and the final score is divided by the best candidate score to fall into
 * [0, 1]. Neighbours come from the offline co-occurrence matrix in {@code item_similarity}.
 */
@Component
public class ItemCfRecallChannel implements RecallChannel {

    private final InMemoryStore store;
    private final VideoRecProperties properties;

    public ItemCfRecallChannel(InMemoryStore store, VideoRecProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "itemcf";
    }

    @Override
    public List<Candidate> recall(RecallRequest request) {
        List<RecallRequest.PositiveAction> positives = request.positives();
        if (positives == null || positives.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.ItemCf cfg = properties.getItemcf();
        int seedCount = Math.min(cfg.getSeedLimit(), positives.size());
        Set<Long> seeds = new HashSet<>();
        for (int i = 0; i < seedCount; i++) {
            seeds.add(positives.get(i).videoId());
        }

        // value = [sum of weighted similarities, best single contribution, videoId of that best seed]
        Map<Long, double[]> aggregate = new HashMap<>();
        for (int i = 0; i < seedCount; i++) {
            RecallRequest.PositiveAction seed = positives.get(i);
            double seedWeight = ActionType.weight(seed.actionType()) * Math.pow(cfg.getSeedDecay(), i);
            if (seedWeight <= 0) {
                continue;
            }
            for (InMemoryStore.Similarity sim : store.similar(seed.videoId())) {
                long candidateId = sim.similarItemId();
                if (seeds.contains(candidateId)) {
                    continue;
                }
                Video video = store.video(candidateId);
                if (video == null || !video.available()) {
                    continue;
                }
                double contribution = sim.score() * seedWeight;
                double[] acc = aggregate.computeIfAbsent(candidateId, k -> new double[]{0.0, 0.0, seed.videoId()});
                acc[0] += contribution;
                if (contribution > acc[1]) {
                    acc[1] = contribution;
                    acc[2] = seed.videoId();
                }
            }
        }
        if (aggregate.isEmpty()) {
            return List.of();
        }

        List<Map.Entry<Long, double[]>> ordered = new ArrayList<>(aggregate.entrySet());
        ordered.sort(Comparator.<Map.Entry<Long, double[]>>comparingDouble(e -> -e.getValue()[0])
                .thenComparingLong(Map.Entry::getKey));
        double topScore = ordered.get(0).getValue()[0];
        int limit = Math.min(properties.getRecall().getPoolSize(), ordered.size());
        List<Candidate> candidates = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Map.Entry<Long, double[]> entry = ordered.get(i);
            long candidateId = entry.getKey();
            Video video = store.video(candidateId);
            if (video == null) {
                continue;
            }
            long bestSeedId = (long) entry.getValue()[2];
            Video bestSeed = store.video(bestSeedId);
            String seedTitle = bestSeed == null ? "最近喜欢的内容" : "《" + shorten(bestSeed.title(), 24) + "》";
            double score = topScore > 0 ? entry.getValue()[0] / topScore : 0.0;
            candidates.add(new Candidate(candidateId, score, "看过" + seedTitle + "的人还看了"));
        }
        return candidates;
    }

    private static String shorten(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "…";
    }
}
