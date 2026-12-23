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
 */
@Service
public class RerankService {

    private final VideoRecProperties properties;

    public RerankService(VideoRecProperties properties) {
        this.properties = properties;
    }

    public List<RankingService.Ranked> rerank(List<RankingService.Ranked> ranked, Set<Long> recentlyWatched, int count) {
        if (count <= 0 || ranked == null || ranked.isEmpty()) {
            return List.of();
        }
        VideoRecProperties.Rerank cfg = properties.getRerank();
        Set<Long> watched = recentlyWatched == null ? Set.of() : recentlyWatched;

        List<RankingService.Ranked> remaining = new ArrayList<>();
        Set<String> seenTitles = new HashSet<>();
        for (RankingService.Ranked r : ranked) {
            Video video = r.video();
            if (watched.contains(video.id())) {
                continue;
            }
            if (!seenTitles.add(Titles.normalize(video.title()))) {
                continue;
            }
            remaining.add(r);
        }

        Map<Long, Integer> authorCounts = new HashMap<>();
        Map<Long, Integer> categoryCounts = new HashMap<>();
        List<RankingService.Ranked> result = new ArrayList<>(Math.min(count, remaining.size()));
        Long lastCategory = null;
        Long lastAuthor = null;
        while (result.size() < count) {
            int window = Math.min(cfg.getDiversityWindow(), remaining.size());
            List<RankingService.Ranked> windowEligible = new ArrayList<>();
            for (int i = 0; i < window; i++) {
                if (isCapEligible(remaining.get(i), authorCounts, categoryCounts, cfg)) {
                    windowEligible.add(remaining.get(i));
                }
            }
            if (windowEligible.isEmpty()) {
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
        Video video = ranked.video();
        return authorCounts.getOrDefault(video.authorId(), 0) < cfg.getMaxPerAuthor()
                && categoryCounts.getOrDefault(video.categoryId(), 0) < cfg.getMaxPerCategory();
    }

    private static RankingService.Ranked pickByDiversity(
            List<RankingService.Ranked> windowEligible, Long lastCategory, Long lastAuthor) {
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
