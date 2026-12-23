package com.videorec.ranking;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import com.videorec.recall.QuotaFuser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 打分公式的纯单元测试（不启动 Spring）。
 *
 * <p>中文学习说明：用 Mockito mock 出 {@link InMemoryStore} 的少量数据 + 手写
 * {@code QuotaFuser.FusedCandidate} + 固定 {@code now}，逐项验证
 * {@code final = 0.60*recall + 0.25*hotNorm + 0.15*freshness}、新鲜度半衰期、下架/黑名单/未知
 * 影片被丢弃、同分排序与 tie-break。学“如何给纯计算类写快速、确定的单测”：不依赖数据库/时钟/
 * 随机数，所有时间都用常量 NOW 表达。</p>
 */
class RankingServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long DAY = 86_400L;

    private final InMemoryStore store = mock(InMemoryStore.class);
    private final VideoRecProperties props = new VideoRecProperties();

    private static Video video(long id, long publishTime, int status, int blacklisted) {
        return new Video(id, "影片" + id, 1L, "动画", List.of("动画"), 120, 101L, "作者",
                "/covers/" + id + ".svg", 1000, status, blacklisted, publishTime);
    }

    private static QuotaFuser.FusedCandidate fused(long id, double score) {
        return new QuotaFuser.FusedCandidate(id, score, "hot", List.of("hot"), "reason");
    }

    @Test
    void combinesRecallHotAndFreshnessWithDefaultWeights() {
        when(store.maxHotScore()).thenReturn(1.0);
        when(store.hotScore(1L)).thenReturn(1.0);
        when(store.hotScore(2L)).thenReturn(0.0);
        when(store.video(1L)).thenReturn(video(1, NOW, 1, 0));
        when(store.video(2L)).thenReturn(video(2, NOW - 30 * DAY, 1, 0));

        List<RankingService.Ranked> ranked = new RankingService(store, props).rank(
                List.of(fused(1, 0.8), fused(2, 0.9)), NOW);

        // id1: .60*.8 + .25*1.0 + .15*1.0 = .88 ; id2: .60*.9 + .25*0 + .15*.5 = .615
        assertThat(ranked).extracting(r -> r.video().id()).containsExactly(1L, 2L);
        assertThat(ranked.get(0).finalScore()).isCloseTo(0.88, within(1e-9));
        assertThat(ranked.get(0).hotNorm()).isCloseTo(1.0, within(1e-9));
        assertThat(ranked.get(0).freshness()).isCloseTo(1.0, within(1e-9));
        assertThat(ranked.get(1).finalScore()).isCloseTo(0.615, within(1e-9));
        assertThat(ranked.get(1).hotNorm()).isCloseTo(0.0, within(1e-9));
        assertThat(ranked.get(1).freshness()).isCloseTo(0.5, within(1e-9));
    }

    @Test
    void dropsUnknownOfflineAndBlacklistedVideos() {
        when(store.video(1L)).thenReturn(video(1, NOW, 1, 0));
        when(store.video(2L)).thenReturn(null);
        when(store.video(3L)).thenReturn(video(3, NOW, 0, 0));
        when(store.video(4L)).thenReturn(video(4, NOW, 1, 1));

        List<RankingService.Ranked> ranked = new RankingService(store, props).rank(
                List.of(fused(1, 0.9), fused(2, 0.8), fused(3, 0.7), fused(4, 0.6)), NOW);

        assertThat(ranked).extracting(r -> r.video().id()).containsExactly(1L);
    }

    @Test
    void equalFinalScoresFallBackToRecallScoreThenHotThenVideoId() {
        props.getRanking().setRecallWeight(1.0);
        props.getRanking().setHotWeight(0.0);
        props.getRanking().setFreshnessWeight(0.0);
        when(store.video(10L)).thenReturn(video(10, NOW, 1, 0));
        when(store.video(9L)).thenReturn(video(9, NOW, 1, 0));
        when(store.video(8L)).thenReturn(video(8, NOW, 1, 0));
        when(store.hotScore(8L)).thenReturn(0.9);
        when(store.maxHotScore()).thenReturn(1.0);

        List<RankingService.Ranked> ranked = new RankingService(store, props).rank(
                List.of(fused(10, 0.5), fused(9, 0.5), fused(8, 0.5)), NOW);

        // All final scores are 0.5; the hot normalisation (even at weight 0) breaks the tie first.
        assertThat(ranked).extracting(r -> r.video().id()).containsExactly(8L, 9L, 10L);
        assertThat(ranked).allSatisfy(r -> assertThat(r.finalScore()).isCloseTo(0.5, within(1e-9)));
    }

    @Test
    void futurePublishTimeClampsFreshnessToOne() {
        props.getRanking().setRecallWeight(0.0);
        props.getRanking().setHotWeight(0.0);
        props.getRanking().setFreshnessWeight(0.15);
        when(store.video(1L)).thenReturn(video(1, NOW + 100 * DAY, 1, 0));

        List<RankingService.Ranked> ranked = new RankingService(store, props).rank(List.of(fused(1, 0.2)), NOW);

        assertThat(ranked).hasSize(1);
        assertThat(ranked.get(0).freshness()).isCloseTo(1.0, within(1e-9));
        assertThat(ranked.get(0).finalScore()).isCloseTo(0.15, within(1e-9));
    }

    @Test
    void nullOrEmptyInputReturnsEmptyList() {
        RankingService service = new RankingService(store, props);

        assertThat(service.rank(null, NOW)).isEmpty();
        assertThat(service.rank(List.of(), NOW)).isEmpty();
    }
}
