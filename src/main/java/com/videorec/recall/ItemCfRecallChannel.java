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
 *
 * <p><b>中文学习说明：</b>“看了 A 的人还看了 B”的离线版协同过滤。真正相似度计算在
 * {@code scripts/prepare_data.py} 里（基于同一用户共同高评分，余弦 + 最小共现阈值），这里只做在线
 * 查表与加权求和。直觉：用户最近喜欢过的每部片子都是一颗“种子”，每颗种子把自己的相似邻居按
 * “相似度 × 种子权重”投票；越新、动作越重（收藏>点赞>完播>播放）的种子票越重。分数除以最高分
 * 是为了与其他通道可比。排序时“分数高、videoId 小”优先；种子里出现过的视频直接跳过（已经在看过的
 * 片子里，不该再推）。解释文案只点出贡献最大的那颗种子——这是简化，不是全部贡献来源。</p>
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
        // positives 已按时间倒序（最新在前）。取前 seedLimit 个作为种子；用 Set 去重防止同一视频
        // 反复出现时被重复投票，同时用于后面“排除种子自身”。
        int seedCount = Math.min(cfg.getSeedLimit(), positives.size());
        Set<Long> seeds = new HashSet<>();
        for (int i = 0; i < seedCount; i++) {
            seeds.add(positives.get(i).videoId());
        }

        // value = [sum of weighted similarities, best single contribution, videoId of that best seed]
        // 为什么用 double[3] 而不是小对象：内层循环是热点路径，数组就够用；第 2、3 位只为了给解释文案
        // 找到“贡献最大的种子”，不影响分数本身。
        Map<Long, double[]> aggregate = new HashMap<>();
        for (int i = 0; i < seedCount; i++) {
            RecallRequest.PositiveAction seed = positives.get(i);
            // i 是“在最新到最旧中的名次”，所以第 0 个种子衰减为 1，第 1 个是 seedDecay，以此类推。
            // 动作强度来自 ActionType.weight：收藏(4) > 点赞(3) > 完播(2) > 播放(1)，曝光/点击不会进正反馈。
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
                // 每个邻居的“得票”= 种子权重 × 该种子到邻居的相似度；同一邻居被多个种子投的票会累加。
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
        // 归一化：把本路最高分缩放到 1.0，使不同通道的分数可比较；若 topScore<=0（理论上不会）则给 0。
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
            // 解释文案是给终端用户看的，所以把种子标题截到 24 个字符，避免过长；拿不到标题时给通用措辞。
            String seedTitle = bestSeed == null ? "最近喜欢的内容" : "《" + shorten(bestSeed.title(), 24) + "》";
            double score = topScore > 0 ? entry.getValue()[0] / topScore : 0.0;
            candidates.add(new Candidate(candidateId, score, "看过" + seedTitle + "的人还看了"));
        }
        return candidates;
    }

    private static String shorten(String text, int maxChars) {
        // 截断而不是抛错：标题为空/超长都不应影响召回本身，解释文案只是附加信息。
        if (text == null) {
            return "";
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "…";
    }
}
