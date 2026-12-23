package com.videorec.ranking;

import com.videorec.config.VideoRecProperties;
import com.videorec.domain.Video;
import com.videorec.support.Titles;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic v1 rerank / diversity rules, applied in this order:
 *
 * <ol>
 *   <li><b>watched filter</b>: drop videos the user watched inside the configured window (the set is
 *       computed by the service from actions 3/4/5/6/7); already-watched videos are never shown.</li>
 *   <li><b>title dedupe</b>: normalise the title (trim, lowercase, collapse whitespace); keep the
 *       highest-ranked version of a duplicated title.</li>
 *   <li><b>author cap</b> ({@code maxPerAuthor}) and <b>category cap</b> ({@code maxPerCategory}).</li>
 *   <li><b>windowed diversity</b>: among the first {@code diversityWindow} still-eligible candidates,
 *       pick the one that is least similar to the previous pick (prefer a different category AND a
 *       different author, then one difference, then the first eligible). Ties keep score order.</li>
 * </ol>
 *
 * If every candidate inside the diversity window is blocked by a cap, the next cap-eligible
 * candidate further down the list is taken. The output is a prefix of at most {@code count} items
 * in final rank order.
 *
 * <p><b>中文学习说明：</b>排序只解决“相关不相关”，但直接把前 20 条给用户会有三类体验问题：刚看过的
 * 还推、同名视频重复、同一作者/类目扎堆。重排就是在线路末尾加的一层确定性规则，顺序固定为：
 * 1) <b>已看过滤</b>（硬约束，集合由 RecommendService 从 H2 查最近 7 天播放及以上行为得到）；
 * 2) <b>标题去重</b>（规范化后同名只保留排名最高的那条）；
 * 3) 逐条挑选时执行 <b>作者上限 2、类目上限 4</b>；4) <b>窗口打散</b>：每次只在剩余候选的前
 * {@code diversityWindow}=3 个“还有额度”的候选里挑一个与上一次选择差异最大的（类目不同+1 分、
 * 作者不同+1 分，同分取靠前），而不是简单地轮转。这样只在前 3 个里重排，相关性损失小；如果窗口内
 * 3 个都被额度挡住，就继续往后扫第一个有额度的候选，避免过早结束。注意 {@code lastCategory/lastAuthor}
 * 只记“上一次选择”，所以是局部相邻打散，不保证全局类目交替。整个方法确定性的、无状态，便于测试。</p>
 */
@Service
public class RerankService {

    private final VideoRecProperties properties;

    public RerankService(VideoRecProperties properties) {
        this.properties = properties;
    }

    /**
     * 对排序结果做过滤、去重、限额和打散，返回最多 {@code count} 条。
     *
     * <p>中文：{@code recentlyWatched} 由调用方传入（null 视为空集合）；重排自身不查库、不读时钟，
     * 只依赖输入与配置，所以单测可以直接构造候选。{@code count <= 0} 或空输入返回空列表。</p>
     */
    public List<RankingService.Ranked> rerank(List<RankingService.Ranked> ranked, Set<Long> recentlyWatched, int count) {
        if (count <= 0 || ranked == null || ranked.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.Rerank cfg = properties.getRerank();
        Set<Long> watched = recentlyWatched == null ? Set.of() : recentlyWatched;

        // 第 1、2 步一次性过滤：先排除已看，再做标题去重。remaining 始终保持“当前仍可选的候选”，
        // 且因为原 ranked 已按分数有序，remaining 的前几项就是当前最相关的一批。
        // 注意：已看过滤放在重排而不是召回，是为了让 4 路召回保持简单、不各写一遍；代价是候选池里
        // 已看视频先占配额（配额损失由候选冗余兜住，兜底只在重排后无结果时触发）。
        List<RankingService.Ranked> remaining = new ArrayList<>();
        Set<String> seenTitles = new HashSet<>();
        for (RankingService.Ranked r : ranked) {
            Video video = r.video();
            if (watched.contains(video.id())) {
                continue;
            }
            // Titles.normalize：trim + 小写 + 折叠空白。add 返回 false 说明已有同名标题，跳过（保留先出现的，
            // 也就是排名更高的那条）。
            if (!seenTitles.add(Titles.normalize(video.title()))) {
                continue;
            }
            remaining.add(r);
        }

        // 只统计“最终选中”的条数，用来执行上限；选中的作者/类目额度耗尽后，其余同作者/同类目候选
        // 在 isCapEligible 里被挡（但它们还留在 remaining 里，后面有 slot 时仍可能被挑，只要上限没满）。
        Map<Long, Integer> authorCounts = new HashMap<>();
        Map<Long, Integer> categoryCounts = new HashMap<>();
        List<RankingService.Ranked> result = new ArrayList<>(Math.min(count, remaining.size()));
        Long lastCategory = null;
        Long lastAuthor = null;
        while (result.size() < count) {
            // 只看 remaining 最前面的 window 个（默认 3）——这是“打散窗口”：只在少量最相关候选里重排。
            int window = Math.min(cfg.getDiversityWindow(), remaining.size());
            List<RankingService.Ranked> windowEligible = new ArrayList<>();
            for (int i = 0; i < window; i++) {
                if (isCapEligible(remaining.get(i), authorCounts, categoryCounts, cfg)) {
                    windowEligible.add(remaining.get(i));
                }
            }
            if (windowEligible.isEmpty()) {
                // 窗口内全被上限挡住：向更后面找第一个还有额度的候选（而不是结束）。如果整张表都不合格，
                // 才 break；此时返回条数 < count，这是上限规则下的正确结果（不是错误）。
                RankingService.Ranked found = null;
                for (int i = window; i < remaining.size(); i++) {
                    if (isCapEligible(remaining.get(i), authorCounts, categoryCounts, cfg)) {
                        found = remaining.get(i);
                        break;
                    }
                }
                if (found == null) {
                    break;
                }
                windowEligible.add(found);
            }
            RankingService.Ranked chosen = pickByDiversity(windowEligible, lastCategory, lastAuthor);
            // 从 remaining 移除（O(n)，但候选池最多 ~200）；记录选中并更新作者/类目计数与“上一次”状态。
            remaining.remove(chosen);
            result.add(chosen);
            Video video = chosen.video();
            authorCounts.merge(video.authorId(), 1, Integer::sum);
            categoryCounts.merge(video.categoryId(), 1, Integer::sum);
            lastCategory = video.categoryId();
            lastAuthor = video.authorId();
        }
        return result;
    }

    private static boolean isCapEligible(
            RankingService.Ranked ranked,
            Map<Long, Integer> authorCounts,
            Map<Long, Integer> categoryCounts,
            VideoRecProperties.Rerank cfg) {
        // 两个上限是“且”的关系：作者没满 且 类目没满 才可被挑。默认每作者最多 2 条、每类目最多 4 条。
        Video video = ranked.video();
        return authorCounts.getOrDefault(video.authorId(), 0) < cfg.getMaxPerAuthor()
                && categoryCounts.getOrDefault(video.categoryId(), 0) < cfg.getMaxPerCategory();
    }

    private static RankingService.Ranked pickByDiversity(
            List<RankingService.Ranked> windowEligible, Long lastCategory, Long lastAuthor) {
        // 多样分：类目不同于上一次 +1，作者不同于上一次 +1（都不同=2，都相同=0）。
        // 只在 windowEligible 内比较；同分保留先遇到的（即窗口中排名更靠前的），所以不会无谓牺牲相关性。
        RankingService.Ranked best = windowEligible.get(0);
        int bestScore = -1;
        for (RankingService.Ranked candidate : windowEligible) {
            Video video = candidate.video();
            int diversity = (lastCategory == null || video.categoryId() != lastCategory ? 1 : 0)
                    + (lastAuthor == null || video.authorId() != lastAuthor ? 1 : 0);
            if (diversity > bestScore) {
                bestScore = diversity;
                best = candidate;
            }
        }
        return best;
    }

}
