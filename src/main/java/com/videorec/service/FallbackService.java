package com.videorec.service;

import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import com.videorec.support.Titles;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hot-list fallback. Order: the offline hot list (Top 200) first, then - only if the hot list cannot
 * fill {@code count} after filtering - other available videos by playCount desc, id asc. Both passes
 * try to exclude the 7-day watched set first; if that still cannot fill {@code count} (for example a
 * user who watched everything), the same two passes are repeated without the watched filter so the
 * fallback always returns content while the catalog has available videos.
 *
 * <p>Fallback items still obey the safety rules: offline / blacklisted videos are never returned and
 * duplicated titles (case/whitespace-insensitive) are shown once. Called for missing users, users
 * without positive history, recall timeout / error and when rerank leaves nothing.</p>
 *
 * <p><b>中文学习说明：</b>兜底的目标是“<b>有内容可看</b>”，而不是个性化。总共四轮取数：
 * ① 热榜里没看过的 → ② 全站在架视频按播放量补足没看过的 → 仍然不够且用户有已看记录时 →
 * ③ 重扫热榜（<b>放宽已看</b>）→ ④ 重扫全站按播放量（放宽已看）。只有前两轮能把条数填满，
 * 后两轮根本不会执行。为什么允许放宽已看：极端用户可能把能看的都看过了，这时返回“看过的好内容”
 * 比返回空列表/不足条数更合理；文案里带“已看放宽”提示。安全性不放松：下架/黑名单永不出现、
 * 同一视频不重复、规范化后同名标题只出现一次（跨轮也去重）。分数只用于排序观感：热榜项用
 * 归一化热榜分，补位项用 0.5×播放量/最大播放量；{@code RecommendService} 会把它们标为
 * {@code fallback_hot} 来源。注意它直接读内存快照，不查用户表、不写日志（调用方负责写 rec_log）。</p>
 */
@Service
public class FallbackService {

    /** 兜底条目：video + 分数（热榜归一化分或 0.5×播放比）+ 中文原因（会展示给用户，也在测试中断言）。 */
    public record FallbackItem(Video video, double score, String reason) {
    }

    private final InMemoryStore store;

    public FallbackService(InMemoryStore store) {
        this.store = store;
    }

    /**
     * 按热榜→播放量、先排除已看→必要时放宽已看的顺序，返回最多 {@code count} 条可用的兜底结果。
     *
     * <p>中文：{@code watched} 可为 null；{@code count<=0} 返回空。方法无状态、不访问数据库，
     * 所以可以脱离 Spring 直接单测。</p>
     */
    public List<FallbackItem> fallback(Set<Long> watched, int count) {
        if (count <= 0) {
            return List.of();
        }
        Set<Long> excluded = watched == null ? Set.of() : watched;
        Set<Long> picked = new HashSet<>();
        Set<String> seenTitles = new HashSet<>();
        List<FallbackItem> result = new ArrayList<>(Math.min(count, 64));

        double maxHot = store.maxHotScore();
        long maxPlay = store.maxPlayCount();
        // 第 1 轮：热榜（已按名次排好），跳过下架、已看、已选、重名标题。用 picked 与 seenTitles 两个集合
        // 分别防“同一视频”和“不同视频但同名”的重复——跨轮也复用，保证全局不重复。
        for (InMemoryStore.HotEntry entry : store.hotEntries()) {
            if (result.size() >= count) {
                break;
            }
            Video video = store.video(entry.videoId());
            if (video == null || !video.available() || excluded.contains(video.id()) || picked.contains(video.id())) {
                continue;
            }
            if (!seenTitles.add(Titles.normalize(video.title()))) {
                continue;
            }
            picked.add(video.id());
            // 热榜项分数 = 热榜分 / 榜首分，落在 (0,1]；给用户观感上比补位项更“热”。
            double score = maxHot > 0 ? entry.score() / maxHot : 0.0;
            result.add(new FallbackItem(video, score, "热门兜底 · 第" + entry.rankNo() + "名"));
        }

        if (result.size() < count) {
            // 第 2 轮：热榜不够就补全站播放量高的其它在架视频。这里不走热榜已选的，按 playCount 降序、
            // id 升序（并列时确定）。计算 maxPlay 的播放量归一化让补位分不超过 0.5。
            List<Video> rest = new ArrayList<>();
            for (Video video : store.allVideos()) {
                if (video.available() && !excluded.contains(video.id()) && !picked.contains(video.id())) {
                    rest.add(video);
                }
            }
            rest.sort(Comparator.<Video>comparingLong(v -> -v.playCount()).thenComparingLong(Video::id));
            for (Video video : rest) {
                if (result.size() >= count) {
                    break;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxPlay > 0 ? 0.5 * video.playCount() / maxPlay : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 高播放补位"));
            }
        }

        if (result.size() < count && !excluded.isEmpty()) {
            // Last resort: the user has already watched nearly everything. Availability and title
            // dedupe still hold; only the "recently watched" preference is relaxed so a fallback
            // response is never empty while the catalog has content.
            // 中文：只有 watched 非空才需要放宽已看（否则前两轮已能遍历所有候选）；文案标明“已看放宽”。
            for (InMemoryStore.HotEntry entry : store.hotEntries()) {
                if (result.size() >= count) {
                    break;
                }
                Video video = store.video(entry.videoId());
                if (video == null || !video.available() || picked.contains(video.id())) {
                    continue;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxHot > 0 ? entry.score() / maxHot : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 已看放宽 · 第" + entry.rankNo() + "名"));
            }
        }
        if (result.size() < count && !excluded.isEmpty()) {
            // 第 4 轮：放宽已看后的全站播放量补位。如果这里仍不足 count，只可能是全站可推内容就不够，
            // 或者同名去重把剩余的都消掉了——不是逻辑错误。
            List<Video> remaining = new ArrayList<>();
            for (Video video : store.allVideos()) {
                if (video.available() && !picked.contains(video.id())) {
                    remaining.add(video);
                }
            }
            remaining.sort(Comparator.<Video>comparingLong(v -> -v.playCount()).thenComparingLong(Video::id));
            for (Video video : remaining) {
                if (result.size() >= count) {
                    break;
                }
                if (!seenTitles.add(Titles.normalize(video.title()))) {
                    continue;
                }
                picked.add(video.id());
                double score = maxPlay > 0 ? 0.5 * video.playCount() / maxPlay : 0.0;
                result.add(new FallbackItem(video, score, "热门兜底 · 已看放宽 · 高播放补位"));
            }
        }
        return result;
    }
}
