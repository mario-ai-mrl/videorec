package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

/**
 * 配额分配与候选融合的纯单元测试。
 *
 * <p>中文学习说明：这里固定了“最大余数法”配额的精确结果（例如 200 池 + 30/40/20/10 →
 * 60/80/40/20；并列时靠前的通道先拿余数），以及非法权重（负数/0/NaN/Infinity/空表）会抛
 * {@link IllegalArgumentException}。{@code fuse} 部分验证：同一视频被多路命中只保留最高分，
 * {@code primaryChannel}/{@code reason} 取最高分那一路，{@code channels} 保留所有来源；
 * 同分时按 videoId 升序（不是按通道顺序）；每个通道最多贡献配额条；{@code selectedByChannel}
 * 在去重前按“选中上限”计数。无候选/配额为 0 的通道不贡献结果。可对照 {@link QuotaFuser} 的
 * JavaDoc 逐条看。</p>
 */
class QuotaFuserTest {

    private final QuotaFuser fuser = new QuotaFuser();

    private static LinkedHashMap<String, Double> weights(Object... pairs) {
        LinkedHashMap<String, Double> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], (Double) pairs[i + 1]);
        }
        return result;
    }

    private static RecallChannel.Candidate candidate(long id, double score, String reason) {
        return new RecallChannel.Candidate(id, score, reason);
    }

    @Test
    void defaultPoolOf200SplitsInto60_80_40_20() {
        LinkedHashMap<String, Integer> quotas =
                fuser.allocate(200, new VideoRecProperties().getRecall().getQuota());

        assertThat(quotas).containsExactly(
                entry("hot", 60), entry("itemcf", 80), entry("tag", 40), entry("new", 20));
    }

    @Test
    void largestRemainderGivesLeftoverSlotsToEarlierChannelsOnTies() {
        LinkedHashMap<String, Integer> quotas = fuser.allocate(7, weights("a", 1.0, "b", 1.0, "c", 1.0));

        assertThat(quotas).containsExactly(entry("a", 3), entry("b", 2), entry("c", 2));
        assertThat(quotas.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(7);
    }

    @Test
    void integerWeightsArePreservedExactly() {
        LinkedHashMap<String, Integer> quotas = fuser.allocate(200, weights(
                "hot", 0.30, "itemcf", 0.40, "tag", 0.20, "new", 0.10));

        assertThat(quotas).containsExactly(
                entry("hot", 60), entry("itemcf", 80), entry("tag", 40), entry("new", 20));
    }

    @Test
    void zeroPoolAllocatesZeroToEveryChannel() {
        LinkedHashMap<String, Integer> quotas = fuser.allocate(0, weights("hot", 1.0, "tag", 2.0));

        assertThat(quotas).containsExactly(entry("hot", 0), entry("tag", 0));
    }

    @Test
    void invalidInputsAreRejected() {
        assertThatThrownBy(() -> fuser.allocate(-1, weights("hot", 1.0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, weights()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, weights("hot", 0.0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, weights("hot", -1.0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, weights("hot", Double.NaN)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fuser.allocate(10, weights("hot", Double.POSITIVE_INFINITY)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fusionDeduplicatesAcrossChannelsAndKeepsTheHighestScoreAndAllSources() {
        LinkedHashMap<String, Integer> quotas = fuser.allocate(200, weights(
                "hot", 0.30, "itemcf", 0.40, "tag", 0.20, "new", 0.10));
        Map<String, List<RecallChannel.Candidate>> byChannel = new LinkedHashMap<>();
        byChannel.put("hot", List.of(candidate(5, 0.90, "h5"), candidate(6, 0.80, "h6")));
        byChannel.put("itemcf", List.of(candidate(5, 0.95, "i5"), candidate(7, 0.70, "i7")));
        byChannel.put("tag", List.of(candidate(8, 0.60, "tag8")));
        byChannel.put("new", List.of(candidate(9, 0.50, "new9")));

        QuotaFuser.FuseResult result = fuser.fuse(quotas, byChannel);

        assertThat(result.candidates()).extracting(QuotaFuser.FusedCandidate::videoId)
                .containsExactly(5L, 6L, 7L, 8L, 9L);
        QuotaFuser.FusedCandidate five = result.candidates().get(0);
        assertThat(five.score()).isEqualTo(0.95);
        assertThat(five.primaryChannel()).isEqualTo("itemcf");
        assertThat(five.channels()).containsExactly("hot", "itemcf");
        assertThat(five.reason()).isEqualTo("i5");
        assertThat(result.selectedByChannel()).containsExactly(
                entry("hot", 2), entry("itemcf", 2), entry("tag", 1), entry("new", 1));
    }

    @Test
    void equalScoresAreOrderedByVideoIdAndQuotaCapsTheChannel() {
        LinkedHashMap<String, Integer> quotas = new LinkedHashMap<>();
        quotas.put("hot", 2);
        Map<String, List<RecallChannel.Candidate>> byChannel = new LinkedHashMap<>();
        byChannel.put("hot", List.of(candidate(10, 0.5, "a"), candidate(8, 0.5, "b"),
                candidate(9, 0.5, "c"), candidate(7, 0.5, "d")));

        QuotaFuser.FuseResult result = fuser.fuse(quotas, byChannel);

        assertThat(result.candidates()).extracting(QuotaFuser.FusedCandidate::videoId)
                .containsExactly(7L, 8L);
        assertThat(result.selectedByChannel()).containsExactly(entry("hot", 2));
    }

    @Test
    void zeroQuotaChannelContributesNothing() {
        LinkedHashMap<String, Integer> quotas = new LinkedHashMap<>();
        quotas.put("hot", 0);
        quotas.put("tag", 2);
        Map<String, List<RecallChannel.Candidate>> byChannel = new LinkedHashMap<>();
        byChannel.put("hot", List.of(candidate(1, 0.9, "h")));
        byChannel.put("tag", List.of(candidate(2, 0.8, "t"), candidate(3, 0.7, "t"), candidate(4, 0.6, "t")));

        QuotaFuser.FuseResult result = fuser.fuse(quotas, byChannel);

        assertThat(result.candidates()).extracting(QuotaFuser.FusedCandidate::videoId)
                .containsExactly(2L, 3L);
        assertThat(result.selectedByChannel()).containsExactly(entry("hot", 0), entry("tag", 2));
    }

    @Test
    void missingOrEmptyChannelListsProduceNoCandidates() {
        LinkedHashMap<String, Integer> quotas = new LinkedHashMap<>();
        quotas.put("hot", 2);
        quotas.put("tag", 2);
        Map<String, List<RecallChannel.Candidate>> byChannel = new LinkedHashMap<>();
        byChannel.put("hot", List.of());

        QuotaFuser.FuseResult result = fuser.fuse(quotas, byChannel);

        assertThat(result.candidates()).isEmpty();
        assertThat(result.selectedByChannel()).containsExactly(entry("hot", 0), entry("tag", 0));
    }
}
