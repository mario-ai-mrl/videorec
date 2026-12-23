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
 *
 * <p><b>中文学习说明：</b>v1 排序是一个<b>手调权重的线性打分</b>，不是学习出来的模型。它回答：
 * “在多路召回给出的候选里，谁排前面？”三个信号相加：{@code 0.60 × 召回分}（用户兴趣相关度，占主导）、
 * {@code 0.25 × 热榜归一化分}（全站热度，对不在热榜的候选为 0）、{@code 0.15 × 新鲜度}（按 30 天半衰期
 * 指数衰减，新片略加分）。为什么要把 hot/freshness 再叠加一次而不是只用召回分？召回分只反映
 * “像不像用户喜欢的”，会让候选内部缺少全站视角的次序，也可能让很老的内容排前；加性项在相近的
 * 召回分之间起排序/探索作用，但不会压过 0.60 的强相关项。权重、半衰期都在
 * {@code application.yml → videorec.ranking} 里可调。这里还会丢掉已下架/黑名单/未知视频（召回通道
 * 虽然已过滤，排序层仍重新校验——候选可能来自其它未来通道）。最后的并列规则保证结果确定：
 * 先比 finalScore，再比 recall 分，再比热榜分，最后 videoId 小的在前。</p>
 */
@Service
public class RankingService {

    /** 排序中间结果：finalScore 为未舍入的 double（对外响应时才 round4）；hotNorm/freshness 留作调试/解释/单测。 */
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

    /**
     * 给融合候选打分并排序。
     *
     * <p>中文：纯函数式，不写状态；输入是融合候选列表和本次请求的“现在”。用演示时钟的
     * nowEpochSec 而不是系统时间，回放/测试才能复现。返回的是完整的排序列表，后面重排会再筛选。</p>
     */
    public List<Ranked> rank(List<QuotaFuser.FusedCandidate> fused, long nowEpochSec) {
        if (fused == null || fused.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.Ranking cfg = properties.getRanking();
        // 热榜第一名作为归一化分母；maxHot<=0 说明没有热榜数据，此时 hotNorm 全部为 0，不除零。
        double maxHot = store.maxHotScore();
        // 半衰期从“天”换成秒，和 publishTime 的秒单位对齐：age == 1 个半衰期时 freshness 恰好 0.5。
        double halfLifeSeconds = cfg.getFreshnessHalfLifeDays() * 86_400.0;
        List<Ranked> ranked = new ArrayList<>(fused.size());
        for (QuotaFuser.FusedCandidate candidate : fused) {
            Video video = store.video(candidate.videoId());
            // 安全兜底：未知视频读不到，status != AVAILABLE 或 blacklisted 的都不能推荐。即使召回层已过滤，
            // 这里再校验一次（防御性；候选也可能来自以后新增的通道）。
            if (video == null || !video.available()) {
                continue;
            }
            // hotNorm：在热榜上 = 该视频热榜分 / 榜首分，不在热榜 = 0。分母用全局 maxHot 而不是按路归一，
            // 这样 hot 分会随请求变化而“贬值”得一致；它也让“在热榜但排名靠后”的候选有小幅加分。
            double hotNorm = maxHot > 0 ? store.hotScore(video.id()) / maxHot : 0.0;
            // age 取 max(0, …)：数据异常出现“未来发布时间”时按刚发布处理，避免 freshness > 1。
            // pow(0.5, age/halfLife)：刚发布=1，30 天前=0.5，60 天前=0.25，越老越接近 0 但不会负。
            double ageSeconds = Math.max(0, nowEpochSec - video.publishTime());
            double freshness = Math.pow(0.5, ageSeconds / halfLifeSeconds);
            // 三项加权和；权重来自配置。这是 v1 的全部“排序模型”。
            double finalScore = cfg.getRecallWeight() * candidate.score()
                    + cfg.getHotWeight() * hotNorm
                    + cfg.getFreshnessWeight() * freshness;
            ranked.add(new Ranked(candidate, video, finalScore, hotNorm, freshness));
        }
        // 用“取负再比较”实现降序（Java 的 Comparator 没有直接链式 reversed 的 convenient 版本）。
        // 并列时依次比较候选融合分、热榜分，最后以 videoId 升序兜底——保证同输入永远同输出，测试可断言顺序。
        ranked.sort(Comparator.<Ranked>comparingDouble(r -> -r.finalScore())
                .thenComparingDouble(r -> -r.candidate().score())
                .thenComparingDouble(r -> -r.hotNorm())
                .thenComparingLong(r -> r.video().id()));
        return ranked;
    }
}
