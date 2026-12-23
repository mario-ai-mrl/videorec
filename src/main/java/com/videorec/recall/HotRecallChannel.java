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
 *
 * <p><b>中文学习说明：</b>最“朴素”的一路召回：直接读离线算好的近 7 天加权热榜（已按分数降序落成
 * {@code hot_videos.csv}，由 {@link com.videorec.data.DataBootstrap} 在启动时加载进内存）。它不依赖
 * 用户历史，所以也承担兜底时的取数。为什么把分数除以榜首分数：各路召回要进同一个融合/排序池，
 * 量纲必须可比；归一化后热榜第一是 1.0，与 ItemCF/标签通道的“榜首=1.0”对齐。这里不排除已看，
 * 由重排统一处理；但会跳过未知/下架视频（候选条数按真正加入的算，不会因跳过而少给）。</p>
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
            // 用已加入的候选数（而不是遍历下标）做上限：被跳过的下架项不占候选名额。
            if (candidates.size() >= limit) {
                break;
            }
            Video video = store.video(entry.videoId());
            if (video == null || !video.available()) {
                continue;
            }
            double score = maxScore > 0 ? entry.score() / maxScore : 0.0;
            // 解释文案里的名次直接来自离线热榜的 rankNo，用户能看懂“为什么推这个”。
            candidates.add(new Candidate(video.id(), score, "近7天全站热门 · 第" + entry.rankNo() + "名"));
        }
        return candidates;
    }
}
