package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 并行召回编排器的并发/超时测试。
 *
 * <p>中文学习说明：这里用 lambda 造 4 个可控 {@link RecallChannel}（正常/慢/抛异常/等待
 * latch），验证：四路先全部提交再按配额顺序收集（并行，不串行累加耗时）；慢或抛异常的通道
 * 只损失自己的配额，其它通道照常贡献；所有通道异常 → 空结果但 {@code overallTimedOut=false}；
 * 到整体 deadline 时提前结束等待、标记每路 timeout、fused 为空；deadline 早已过期时一个任务
 * 都不提交；融合结果与 {@code selected} 计数对应配额。注意测试用 {@code CountDownLatch}
 * 而不是 long sleep 来“卡住”通道，并给超时阈值留余量，避免机器慢时误抖。</p>
 */
class RecallOrchestratorTest {

    private static final RecallRequest REQUEST = new RecallRequest(1L, 1_800_000_000L,
            List.of(new RecallRequest.PositiveAction(1L, 4, 1_799_000_000L)));

    private static RecallChannel.Candidate candidate(long id, double score, String reason) {
        return new RecallChannel.Candidate(id, score, reason);
    }

    private static RecallChannel channel(String name, Function<RecallRequest, List<RecallChannel.Candidate>> body) {
        return new RecallChannel() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<RecallChannel.Candidate> recall(RecallRequest request) {
                return body.apply(request);
            }
        };
    }

    private static long deadlineIn(VideoRecProperties props) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(props.getRecall().getOverallTimeoutMs());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void channelsRunInParallelAndAllOutcomesAreMerged() {
        VideoRecProperties props = new VideoRecProperties();
        props.getRecall().setChannelTimeoutMs(2000);
        props.getRecall().setOverallTimeoutMs(5000);
        CountDownLatch allEntered = new CountDownLatch(4);
        List<RecallChannel> channels = List.of(
                channel("hot", r -> {
                    allEntered.countDown();
                    awaitLatch(allEntered);
                    return List.of(candidate(1, 0.9, "hot1"));
                }),
                channel("itemcf", r -> {
                    allEntered.countDown();
                    awaitLatch(allEntered);
                    return List.of(candidate(2, 0.8, "itemcf2"));
                }),
                channel("tag", r -> {
                    allEntered.countDown();
                    awaitLatch(allEntered);
                    return List.of(candidate(3, 0.7, "tag3"));
                }),
                channel("new", r -> {
                    allEntered.countDown();
                    awaitLatch(allEntered);
                    return List.of(candidate(4, 0.6, "new4"));
                }));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            long started = System.nanoTime();
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, deadlineIn(props));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(outcome.overallTimedOut()).isFalse();
            assertThat(outcome.fused()).extracting(QuotaFuser.FusedCandidate::videoId)
                    .containsExactly(1L, 2L, 3L, 4L);
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::status)
                    .containsExactly("ok", "ok", "ok", "ok");
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::selected)
                    .containsExactly(1, 1, 1, 1);
            assertThat(outcome.traces()).allSatisfy(trace -> {
                assertThat(trace.timedOut()).isFalse();
                assertThat(trace.error()).isNull();
                assertThat(trace.candidates()).isEqualTo(1);
            });
            // If the four channels ran sequentially the latch would never open within 5s and the
            // whole request would be marked as an overall timeout.
            assertThat(elapsedMs).isLessThan(3000L);
        }
    }

    @Test
    void slowAndFailingChannelsLoseOnlyTheirOwnQuota() {
        VideoRecProperties props = new VideoRecProperties();
        props.getRecall().setChannelTimeoutMs(80);
        props.getRecall().setOverallTimeoutMs(1500);
        List<RecallChannel> channels = List.of(
                channel("hot", r -> List.of(candidate(1, 0.9, "h"))),
                channel("itemcf", r -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return List.of();
                    }
                    return List.of(candidate(2, 0.8, "i"));
                }),
                channel("tag", r -> {
                    throw new IllegalStateException("tag boom");
                }),
                channel("new", r -> List.of(candidate(4, 0.7, "n"))));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            long started = System.nanoTime();
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, deadlineIn(props));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(outcome.overallTimedOut()).isFalse();
            assertThat(outcome.fused()).extracting(QuotaFuser.FusedCandidate::videoId).containsExactly(1L, 4L);
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::channel)
                    .containsExactly("hot", "itemcf", "tag", "new");
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::status)
                    .containsExactly("ok", "timeout", "error", "ok");
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::selected)
                    .containsExactly(1, 0, 0, 1);

            RecallOrchestrator.Trace itemcf = outcome.traces().get(1);
            assertThat(itemcf.timedOut()).isTrue();
            assertThat(itemcf.error()).contains("channel timeout");
            RecallOrchestrator.Trace tag = outcome.traces().get(2);
            assertThat(tag.timedOut()).isFalse();
            assertThat(tag.error()).contains("tag boom");
            assertThat(elapsedMs).isLessThan(800L);
        }
    }

    @Test
    void allChannelErrorsProduceAnEmptyOutcomeThatIsNotAnOverallTimeout() {
        VideoRecProperties props = new VideoRecProperties();
        List<RecallChannel> channels = List.of(
                channel("hot", r -> {
                    throw new RuntimeException("h");
                }),
                channel("itemcf", r -> {
                    throw new RuntimeException("i");
                }),
                channel("tag", r -> {
                    throw new RuntimeException("t");
                }),
                channel("new", r -> {
                    throw new RuntimeException("n");
                }));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, deadlineIn(props));

            assertThat(outcome.overallTimedOut()).isFalse();
            assertThat(outcome.fused()).isEmpty();
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::status)
                    .containsExactly("error", "error", "error", "error");
            assertThat(outcome.traces()).allSatisfy(trace -> {
                assertThat(trace.error()).isNotBlank();
                assertThat(trace.selected()).isZero();
                assertThat(trace.timedOut()).isFalse();
            });
        }
    }

    @Test
    void overallDeadlineCutsTheWaitShortAndMarksEveryChannelTimedOut() {
        VideoRecProperties props = new VideoRecProperties();
        props.getRecall().setChannelTimeoutMs(1000);
        props.getRecall().setOverallTimeoutMs(40);
        List<RecallChannel> channels = List.of(
                channel("hot", r -> sleepAndReturn(500, List.of(candidate(1, 0.9, "h")))),
                channel("itemcf", r -> sleepAndReturn(500, List.of(candidate(2, 0.9, "i")))),
                channel("tag", r -> sleepAndReturn(500, List.of(candidate(3, 0.9, "t")))),
                channel("new", r -> sleepAndReturn(500, List.of(candidate(4, 0.9, "n")))));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            long started = System.nanoTime();
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, deadlineIn(props));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(outcome.overallTimedOut()).isTrue();
            assertThat(outcome.fused()).isEmpty();
            assertThat(outcome.traces()).hasSize(4);
            assertThat(outcome.traces()).allSatisfy(trace -> {
                assertThat(trace.status()).isEqualTo("timeout");
                assertThat(trace.timedOut()).isTrue();
                assertThat(trace.error()).contains("overall deadline");
            });
            assertThat(elapsedMs).isLessThan(700L);
        }
    }

    @Test
    void alreadyExpiredDeadlineDispatchesNothing() {
        VideoRecProperties props = new VideoRecProperties();
        AtomicInteger calls = new AtomicInteger();
        List<RecallChannel> channels = List.of(
                channel("hot", r -> {
                    calls.incrementAndGet();
                    return List.of();
                }),
                channel("itemcf", r -> {
                    calls.incrementAndGet();
                    return List.of();
                }),
                channel("tag", r -> {
                    calls.incrementAndGet();
                    return List.of();
                }),
                channel("new", r -> {
                    calls.incrementAndGet();
                    return List.of();
                }));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, System.nanoTime() - 1_000_000L);

            assertThat(outcome.overallTimedOut()).isTrue();
            assertThat(outcome.fused()).isEmpty();
            assertThat(outcome.traces()).hasSize(4);
            assertThat(outcome.traces()).allSatisfy(trace -> {
                assertThat(trace.status()).isEqualTo("timeout");
                assertThat(trace.timedOut()).isTrue();
            });
            assertThat(calls.get()).isZero();
        }
    }

    @Test
    void quotaFusionAndPerChannelSelectedCountsAreReported() {
        VideoRecProperties props = new VideoRecProperties();
        List<RecallChannel> channels = List.of(
                channel("hot", r -> List.of(candidate(5, 0.9, "h5"), candidate(6, 0.8, "h6"))),
                channel("itemcf", r -> List.of(candidate(5, 0.95, "i5"), candidate(7, 0.7, "i7"))),
                channel("tag", r -> List.of(candidate(8, 0.6, "t8"))),
                channel("new", r -> List.of(candidate(9, 0.5, "n9"))));

        try (RecallOrchestrator orchestrator = new RecallOrchestrator(channels, new QuotaFuser(), props)) {
            RecallOrchestrator.Outcome outcome = orchestrator.recall(REQUEST, deadlineIn(props));

            assertThat(outcome.overallTimedOut()).isFalse();
            assertThat(outcome.quotas()).containsExactly(
                    java.util.Map.entry("hot", 60), java.util.Map.entry("itemcf", 80),
                    java.util.Map.entry("tag", 40), java.util.Map.entry("new", 20));
            assertThat(outcome.fused()).extracting(QuotaFuser.FusedCandidate::videoId)
                    .containsExactly(5L, 6L, 7L, 8L, 9L);
            assertThat(outcome.fused().get(0).score()).isEqualTo(0.95);
            assertThat(outcome.fused().get(0).primaryChannel()).isEqualTo("itemcf");
            assertThat(outcome.fused().get(0).channels()).containsExactly("hot", "itemcf");
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::selected)
                    .containsExactly(2, 2, 1, 1);
            assertThat(outcome.traces()).extracting(RecallOrchestrator.Trace::quota)
                    .containsExactly(60, 80, 40, 20);
        }
    }

    private static List<RecallChannel.Candidate> sleepAndReturn(long millis, List<RecallChannel.Candidate> result) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        return result;
    }
}
