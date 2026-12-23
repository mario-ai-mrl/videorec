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
 *
 * <p><b>中文学习说明：</b>内容画像路：从用户最近的加权正反馈中统计“我偏好的标签”，再给每条视频
 * 按“命中的偏好标签权重之和”打分。两步：1) 先按（动作强度 × 历史衰减）把最近最多 100 条正反馈
 * 的标签累加成偏好向量，只保留 Top5 标签；截断 Top5 是降噪（长尾标签权重小、统计噪声大），也是
 * 控制扫描时的匹配成本。2) 遍历所有在架视频，命中几个 Top 标签就加几次分（多标签命中会叠加——
 * 这是有意的，但会让“标签多”的视频略占便宜）。最后除以本路最高分归一化到 [0,1]。和 ItemCF 的
 * 区别：它不需要“相似视频”矩阵，冷启动的新片也能被标签召回。</p>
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
            // 同样是“最新在前、按名次指数衰减”，但历史更长（最多 100 条）、衰减更慢（0.97），
            // 更偏长期兴趣；ItemCF 只看最近 20 个种子、衰减 0.85，更偏短期。两者互补。
            double weight = ActionType.weight(action.actionType()) * Math.pow(cfg.getHistoryDecay(), i);
            if (weight <= 0) {
                continue;
            }
            Video video = store.video(action.videoId());
            if (video == null) {
                continue;
            }
            // 视频的 tags 里第一个是类目（例如“动画”），后面是风格/情绪标签，所以这里一起统计，
            // “喜欢动画类目”和“喜欢某个风格标签”走同一套加权逻辑，不用两套特征。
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
            // 解释文案最多列 2 个命中的标签，避免 JSON/UI 文案过长；顺序沿用视频自身的 tags 顺序。
            String tagText = String.join("、", s.matched().subList(0, Math.min(2, s.matched().size())));
            candidates.add(new Candidate(s.videoId(), topScore > 0 ? s.score() / topScore : 0.0,
                    "匹配你的偏好标签：" + tagText));
        }
        return candidates;
    }

    private record Scored(long videoId, double score, List<String> matched) {
        // 中间结构：score 是未归一化的偏好分；matched 是命中的标签，用于生成可读解释。
    }
}
