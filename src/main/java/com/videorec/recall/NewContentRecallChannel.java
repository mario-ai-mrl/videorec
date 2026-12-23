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
 *
 * <p><b>中文学习说明：</b>唯一不做个性化的通道：只按“新不新 + 全站播放量”给在架新片打分，作用
 * 是探索/冷启动（不让老热门永远占满）。候选窗口是最近 14 天（可配）发布且在架的视频；新鲜度
 * 从刚发布时的 1.0 线性降到窗口边缘的 0.0，播放量按全站最大值归一。刻意把两个权重配成
 * 0.42 + 0.18 = 0.60 的上限，低于其它通道的 1.0 上限：这样新片能靠 10% 配额进入候选池，但不会
 * 仅凭“新”就压过用户强相关的热门/协同/标签结果。注意新鲜度用的是“演示 now”的秒数，
 * 且边界是“发布时刻 >= now-14天”才入选。</p>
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
            // 只保留在架且窗口内的；正好在窗口边界（publishTime == cutoff）算“新”。
            if (!video.available() || video.publishTime() < cutoff) {
                continue;
            }
            // age 用 max(0, ...) 防止“未来发布时间”的异常数据产生负年龄；freshness 再 clamp 到 [0,1]。
            // 播放量归一用全站最大 playCount（不是窗口内最大），让“新片热门度”与全站量纲一致。
            double ageSeconds = Math.max(0, request.nowEpochSec() - video.publishTime());
            double freshness = Math.max(0.0, Math.min(1.0, 1.0 - ageSeconds / (double) windowSeconds));
            double playNorm = maxPlay > 0 ? video.playCount() / (double) maxPlay : 0.0;
            double score = cfg.getFreshnessWeight() * freshness + cfg.getPopularityWeight() * playNorm;
            // 解释里的“上架 N 天”用向下取整，只用于文案；不参与打分。
            long ageDays = Math.max(0, (long) (ageSeconds / 86_400.0));
            scored.add(new Candidate(video.id(), score, "新内容 · 上架 " + ageDays + " 天"));
        }
        scored.sort(Comparator.<Candidate>comparingDouble(c -> -c.score()).thenComparingLong(Candidate::videoId));
        int limit = Math.min(properties.getRecall().getPoolSize(), scored.size());
        return new ArrayList<>(scored.subList(0, limit));
    }
}
