package com.videorec.ranking;

import com.videorec.config.VideoRecProperties;
import com.videorec.domain.Video;
import com.videorec.recall.QuotaFuser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 重排/打散规则的纯单元测试。
 *
 * <p>中文学习说明：每个测试只造 5–10 个候选，专注一条规则——已看过滤、标题归一化去重（保留分高者）、
 * 同作者上限 2、同类目上限 4、滑动窗口内优先选“不同类目且不同作者”、窗口内都被限额拦时向后找
 * 下一个可选项、count 截断、空输入。重点体会“规则有先后顺序 + 窗口打散”这种确定性贪心算法
 * 是如何用小例子把边界钉死的（例如窗口=1 时退化为纯按分取）。</p>
 */
class RerankServiceTest {

    private final VideoRecProperties props = new VideoRecProperties();
    private final RerankService service = new RerankService(props);

    private static Video video(long id, String title, long categoryId, long authorId) {
        return new Video(id, title, categoryId, "类目" + categoryId, List.of(), 120, authorId, "作者" + authorId,
                "/covers/" + id + ".svg", 1000, 1, 0, 1_800_000_000L);
    }

    private static RankingService.Ranked ranked(long id, String title, long categoryId, long authorId) {
        Video video = video(id, title, categoryId, authorId);
        return new RankingService.Ranked(
                new QuotaFuser.FusedCandidate(id, 1.0, "hot", List.of("hot"), "reason"), video, 1.0, 0.0, 0.0);
    }

    private static List<Long> ids(List<RankingService.Ranked> ranked) {
        return ranked.stream().map(r -> r.video().id()).toList();
    }

    @Test
    void removesRecentlyWatchedVideos() {
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 2, 2), ranked(3, "三", 3, 3));

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(1L), 10);

        assertThat(ids(out)).containsExactly(2L, 3L);
    }

    @Test
    void normalisedTitleDuplicatesKeepTheFirstHighestRankedVideo() {
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "  Deep  Seek ", 1, 1), ranked(2, "deep seek", 2, 2), ranked(3, "别的标题", 3, 3));
        props.getRerank().setMaxPerAuthor(10);
        props.getRerank().setMaxPerCategory(10);

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(), 10);

        assertThat(ids(out)).containsExactly(1L, 3L);
    }

    @Test
    void authorCapIsEnforcedWithDiversityWindowOne() {
        props.getRerank().setDiversityWindow(1);
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 101), ranked(2, "二", 2, 101), ranked(3, "三", 3, 101),
                ranked(4, "四", 4, 102), ranked(5, "五", 5, 103));

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(), 10);

        assertThat(ids(out)).containsExactly(1L, 2L, 4L, 5L);
    }

    @Test
    void categoryCapIsEnforcedWithDiversityWindowOne() {
        props.getRerank().setDiversityWindow(1);
        props.getRerank().setMaxPerAuthor(10);
        props.getRerank().setMaxPerCategory(2);
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 1, 2), ranked(3, "三", 1, 3),
                ranked(4, "四", 2, 4), ranked(5, "五", 2, 5), ranked(6, "六", 2, 6));

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(), 10);

        assertThat(ids(out)).containsExactly(1L, 2L, 4L, 5L);
    }

    @Test
    void windowedDiversityInterleavesCategoriesAndAuthorsBeforeFallingBackToRemainingItems() {
        props.getRerank().setMaxPerAuthor(10);
        props.getRerank().setMaxPerCategory(10);
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 1, 1), ranked(3, "三", 1, 1),
                ranked(4, "四", 2, 2), ranked(5, "五", 2, 2), ranked(6, "六", 2, 2));

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(), 10);

        assertThat(ids(out)).containsExactly(1L, 4L, 2L, 5L, 3L, 6L);
    }

    @Test
    void blockedWindowSkipsAheadToTheNextEligibleCandidate() {
        props.getRerank().setDiversityWindow(2);
        props.getRerank().setMaxPerAuthor(1);
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 2, 1), ranked(3, "三", 3, 1),
                ranked(4, "四", 4, 2), ranked(5, "五", 5, 2));

        List<RankingService.Ranked> out = service.rerank(ranked, Set.of(), 10);

        // After 1, both items in the window (2 and 3) are capped out by the author; 4 is taken.
        assertThat(ids(out)).containsExactly(1L, 4L);
    }

    @Test
    void returnsAtMostCountItemsAndStopsWhenNoCandidateIsEligible() {
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 2, 2), ranked(3, "三", 3, 3));

        assertThat(ids(service.rerank(ranked, Set.of(), 2))).containsExactly(1L, 2L);

        props.getRerank().setMaxPerAuthor(1);
        List<RankingService.Ranked> allSameAuthor = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 2, 1));
        assertThat(ids(service.rerank(allSameAuthor, Set.of(), 10))).containsExactly(1L);
    }

    @Test
    void emptyInputZeroCountAndNullWatchedAreHandled() {
        List<RankingService.Ranked> ranked = List.of(
                ranked(1, "一", 1, 1), ranked(2, "二", 2, 2));

        assertThat(service.rerank(List.of(), Set.of(), 5)).isEmpty();
        assertThat(service.rerank(null, Set.of(), 5)).isEmpty();
        assertThat(service.rerank(ranked, Set.of(), 0)).isEmpty();
        assertThat(ids(service.rerank(ranked, null, 5))).containsExactly(1L, 2L);
    }
}
