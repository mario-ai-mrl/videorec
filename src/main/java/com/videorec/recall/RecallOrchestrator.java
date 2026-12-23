package com.videorec.recall;

import com.videorec.config.VideoRecProperties;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs the recall channels in parallel on a bounded daemon thread pool and enforces two budgets:
 * a per-channel timeout and an overall request deadline. Channels are isolated: a slow, throwing
 * or rejected channel only loses its own quota. If the overall deadline expires while waiting, all
 * still-running channels are cancelled and the outcome is marked {@code overallTimedOut} with no
 * fused candidates - the service then returns the hot-list fallback.
 *
 * <p>Channels are consumed sequentially from the per-channel futures (in quota order) but they were
 * all submitted up front, so total waiting is bounded by the slowest channel rather than their sum.
 * Waiting always ends at min(channelSubmittedAt + channelTimeout, overallDeadline).</p>
 *
 * <p><b>中文学习说明：</b>这是整条链路里最值得反复读的并发类。四个通道<b>先全部提交</b>到有界线程池，
 * 再按配额顺序逐个 {@code future.get()}；因为每个通道的截止时间是从“提交那一刻”算的
 * （{@code submitted + channelTimeout}），所以等待第 2 个通道时它可能早已跑完——总等待时间接近
 * “最慢的通道”，而不是四路耗时之和。每个通道还受整体 {@code deadlineNanos} 约束；若等到整体截止，
 * 取消剩余任务并返回空结果（{@code overallTimedOut=true}），由 {@link com.videorec.service.RecommendService}
 * 统一降级为热门兜底。通道互不连累：慢、抛异常、被线程池拒绝，都只损失它自己的配额。</p>
 *
 * <p>读的时候重点看三处：1) {@code waitUntil = min(submitted+channelTimeout, deadline)} 如何把两层超时
 * 合成一条等待上限；2) 先 {@code now >= waitUntil && !future.isDone()} 判断超时、再 {@code get} 的顺序
 * （否则已经完成的结果会被误判为超时）；3) 任何超时/cancel 之后都要把 trace 补齐，保证响应里的
 * {@code channelTrace} 与配额顺序一一对应。</p>
 */
@Component
public class RecallOrchestrator implements AutoCloseable {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    /**
     * Per-channel execution trace. {@code candidates} is how many candidates the channel returned;
     * {@code selected} is how many of them survived quota fusion and dedupe. {@code status} is one
     * of ok, timeout, error, rejected, skipped.
     *
     * <p>中文：这是给调用方/排查用的“可观测快照”——每个通道配额多少（quota）、召回多少（candidates）、
     * 最终被融合选中多少（selected）、耗时（elapsedMs）、状态（ok/timeout/error/rejected）、
     * 是否超时（timedOut）、错误摘要（error，正常为 null 且被 Jackson non_null 省略）。
     * 注意 {@code selected} 是在 {@link QuotaFuser#fuse} 之后才回填的（构造 Trace 时先填 0）。</p>
     */
    public record Trace(
            String channel,
            int quota,
            int candidates,
            int selected,
            double elapsedMs,
            String status,
            boolean timedOut,
            String error) {
    }

    /** 一次召回的完整结果：融合后的候选 + 各通道配额 + trace + 是否整体超时。 */
    public record Outcome(
            List<QuotaFuser.FusedCandidate> fused,
            Map<String, Integer> quotas,
            List<Trace> traces,
            boolean overallTimedOut) {
    }

    /** 通道内部返回值：候选列表、耗时、错误摘要；通道抛出的异常会被 {@code runChannel} 捕获成 error，不再向上抛。 */
    private record ChannelOutcome(List<RecallChannel.Candidate> candidates, double elapsedMs, String error) {
    }

    private final Map<String, RecallChannel> channels;
    private final QuotaFuser fuser;
    private final VideoRecProperties properties;
    private final ThreadPoolExecutor executor;

    public RecallOrchestrator(List<RecallChannel> channelList, QuotaFuser fuser, VideoRecProperties properties) {
        this.fuser = fuser;
        this.properties = properties;
        // 把 Spring 注入的 4 个召回 bean 按 name 建索引。配额表里的通道必须都存在，注册的通道也必须在
        // 配额表里——两个方向都校验，配置写错/通道漏注册在启动时就失败（fail fast），而不是线上静默少一路。
        Map<String, RecallChannel> byName = new LinkedHashMap<>();
        for (RecallChannel channel : channelList) {
            if (byName.put(channel.name(), channel) != null) {
                throw new IllegalStateException("Duplicate recall channel name: " + channel.name());
            }
        }
        for (String configured : properties.getRecall().getQuota().keySet()) {
            if (!byName.containsKey(configured)) {
                throw new IllegalStateException("Recall channel configured in quota but not registered: " + configured);
            }
        }
        for (String registered : byName.keySet()) {
            if (!properties.getRecall().getQuota().containsKey(registered)) {
                throw new IllegalStateException("Recall channel registered but missing from quota: " + registered);
            }
        }
        this.channels = Collections.unmodifiableMap(byName);

        int threads = Math.max(1, properties.getRecall().getExecutorThreads());
        int queueCapacity = Math.max(0, properties.getRecall().getExecutorQueueCapacity());
        // 为什么是“固定大小 + 有界队列 + AbortPolicy”，而不是 newFixedThreadPool 的无界队列？
        // 无界队列会把突发流量全吞进内存，延迟无上限；这里队列满就直接拒绝该通道（计入 rejected trace），
        // 相当于给召回这层做快速失败/隔离。线程设为 daemon，应用退出时不会被非 daemon 池拖住；
        // allowCoreThreadTimeOut 让空闲线程也能回收。线程名 recall-N 方便线程 dump 时定位。
        this.executor = new ThreadPoolExecutor(
                threads,
                threads,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "recall-" + THREAD_SEQ.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.executor.allowCoreThreadTimeOut(true);
    }

    public Outcome recall(RecallRequest request, long deadlineNanos) {
        long startNanos = System.nanoTime();
        long channelTimeoutMs = properties.getRecall().getChannelTimeoutMs();
        long channelTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(channelTimeoutMs);
        // 配额先按“最大余数法”分配好（如池子 200 → 60/80/40/20）。分配结果同时用于提交、trace 和融合，
        // 全程只算一次，避免不同环节各自取整导致“实际选中数 != 声明配额”。
        LinkedHashMap<String, Integer> quotas = fuser.allocate(
                properties.getRecall().getPoolSize(), properties.getRecall().getQuota());

        Map<String, Future<ChannelOutcome>> futures = new LinkedHashMap<>();
        Map<String, Long> submittedAt = new HashMap<>();
        Map<String, Trace> traces = new LinkedHashMap<>();
        boolean overallTimedOut = false;
        boolean interrupted = false;

        // 第一阶段：只负责“提交任务”。提交前先看整体 deadline 是否已经过了（比如前置历史查询很慢）；
        // 过了的通道不提交，直接记 timeout trace。线程池拒绝（队列满/已关闭）记 rejected，不影响其它通道。
        // 注意 submittedAt 是 submit 之后的时间戳，通道自己的 20ms 预算从这里开始算。
        for (Map.Entry<String, Integer> quota : quotas.entrySet()) {
            String name = quota.getKey();
            long now = System.nanoTime();
            if (now >= deadlineNanos) {
                overallTimedOut = true;
                traces.put(name, new Trace(name, quota.getValue(), 0, 0,
                        round2((now - startNanos) / 1e6), "timeout", true,
                        "overall deadline exceeded before dispatch"));
                continue;
            }
            try {
                futures.put(name, executor.submit(() -> runChannel(name, request)));
                submittedAt.put(name, System.nanoTime());
            } catch (RejectedExecutionException e) {
                traces.put(name, new Trace(name, quota.getValue(), 0, 0, 0.0, "rejected", false,
                        "recall executor queue full or shut down"));
            }
        }

        Map<String, List<RecallChannel.Candidate>> byChannel = new LinkedHashMap<>();
        if (!overallTimedOut) {
            // 第二阶段：按配额顺序收集结果。这里是“顺序等待”，但任务从第一阶段起就在并行跑；
            // 每个 future 的等待上限 = min(该通道提交时间+单路超时, 整体截止时间)。
            // 超时判断都基于单调时钟 System.nanoTime()，不受系统时间调整影响。
            for (Map.Entry<String, Future<ChannelOutcome>> entry : futures.entrySet()) {
                String name = entry.getKey();
                Future<ChannelOutcome> future = entry.getValue();
                int quota = quotas.get(name);
                long submitted = submittedAt.get(name);
                long channelDeadline = submitted + channelTimeoutNanos;
                long waitUntil = Math.min(channelDeadline, deadlineNanos);
                long now = System.nanoTime();
                // A channel may already have completed before its deadline while an earlier channel
                // held this loop until that deadline. Collect that finished result instead of
                // misreporting a timeout solely because we got around to inspecting it late.
                if (now >= waitUntil && !future.isDone()) {
                    // 等待上限已到且尚未完成 → 取消（interrupt）并不再等待该通道。若此刻已达到整体截止，
                    // 置 overallTimedOut 并 break；否则这只是“单路超时”，记 timeout 后继续收集后面的通道。
                    future.cancel(true);
                    if (now >= deadlineNanos) {
                        overallTimedOut = true;
                        traces.put(name, new Trace(name, quota, 0, 0, round2((now - submitted) / 1e6),
                                "timeout", true, "overall deadline exceeded"));
                        break;
                    }
                    traces.put(name, new Trace(name, quota, 0, 0, round2((now - submitted) / 1e6),
                            "timeout", true, "channel timeout after " + channelTimeoutMs + "ms"));
                    continue;
                }
                try {
                    // If the future is already done the wait is effectively zero; a 1ns floor keeps
                    // the timed get() from receiving a non-positive timeout after a late check.
                    // 中文：走到这里有两种可能——(a) 该通道还没到 waitUntil；(b) 它已完成但被前面的通道
                    // “拖着”直到 now>=waitUntil。情况 (b) 不能因为 now 已过 deadline 就误记超时，
                    // 所以先看 isDone，再用至少 1ns 的 get 立即取回已完成的结果。
                    ChannelOutcome outcome = future.get(Math.max(1L, waitUntil - now), TimeUnit.NANOSECONDS);
                    if (outcome.error() != null) {
                        traces.put(name, new Trace(name, quota, 0, 0, round2(outcome.elapsedMs()),
                                "error", false, outcome.error()));
                    } else {
                        byChannel.put(name, outcome.candidates());
                        traces.put(name, new Trace(name, quota, outcome.candidates().size(), 0,
                                round2(outcome.elapsedMs()), "ok", false, null));
                    }
                } catch (TimeoutException e) {
                    // future.get 自己计时超时（与上面的提前判断互为兜底，防止时间精度/调度误差）。
                    future.cancel(true);
                    long after = System.nanoTime();
                    double elapsedMs = round2((after - submitted) / 1e6);
                    if (after >= deadlineNanos) {
                        overallTimedOut = true;
                        traces.put(name, new Trace(name, quota, 0, 0, elapsedMs, "timeout", true,
                                "overall deadline exceeded"));
                        break;
                    }
                    traces.put(name, new Trace(name, quota, 0, 0, elapsedMs, "timeout", true,
                            "channel timeout after " + channelTimeoutMs + "ms"));
                } catch (ExecutionException e) {
                    // runChannel 已把通道异常包成 ChannelOutcome.error，正常不会走到这里；保留以防
                    // 线程池/自定义 Future 实现抛异常。取 cause 的消息给 trace，不向请求线程抛出。
                    traces.put(name, new Trace(name, quota, 0, 0, round2((System.nanoTime() - submitted) / 1e6),
                            "error", false, describe(e.getCause() == null ? e : e.getCause())));
                } catch (InterruptedException e) {
                    // 请求线程被中断（如应用关闭/上游取消）：取消正在等的任务，按整体超时处理，
                    // 并在返回前恢复 interrupt 标志，避免吞掉中断信号。
                    interrupted = true;
                    overallTimedOut = true;
                    future.cancel(true);
                    traces.put(name, new Trace(name, quota, 0, 0, round2((System.nanoTime() - submitted) / 1e6),
                            "timeout", true, "recall interrupted before overall deadline"));
                    break;
                }
            }
        }

        if (overallTimedOut) {
            // 整体预算用完：把还没写 trace 的 future 全部 cancel 并补 timeout trace；
            // 返回空 fused + overallTimedOut=true。注意不返回“部分通道结果”——半份结果会破坏配额/排序假设，
            // 交给上层用兜底更可预期。trace 仍返回，便于排查是哪一路慢、哪一路还没跑到。
            for (Map.Entry<String, Future<ChannelOutcome>> entry : futures.entrySet()) {
                if (!traces.containsKey(entry.getKey())) {
                    entry.getValue().cancel(true);
                    long submitted = submittedAt.getOrDefault(entry.getKey(), startNanos);
                    traces.put(entry.getKey(), new Trace(entry.getKey(), quotas.get(entry.getKey()), 0, 0,
                            round2((System.nanoTime() - submitted) / 1e6), "timeout", true,
                            "overall deadline exceeded"));
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return new Outcome(List.of(), quotas, orderedTraces(quotas, traces), true);
        }

        QuotaFuser.FuseResult fused = fuser.fuse(quotas, byChannel);
        // 融合后才知道每个通道实际被选了多少条，所以在这里用 fused.selectedByChannel 回填 Trace.selected。
        // 通道若没走到任何分支（trace==null），补一条 "channel produced no outcome" 的 error trace，
        // 保证 trace 数量/顺序始终与配额表一致。
        List<Trace> finalTraces = new ArrayList<>(quotas.size());
        for (String name : quotas.keySet()) {
            Trace trace = traces.get(name);
            if (trace == null) {
                trace = new Trace(name, quotas.get(name), 0, 0, 0.0, "error", false,
                        "channel produced no outcome");
            }
            finalTraces.add(new Trace(trace.channel(), trace.quota(), trace.candidates(),
                    fused.selectedByChannel().getOrDefault(name, 0), trace.elapsedMs(), trace.status(),
                    trace.timedOut(), trace.error()));
        }
        return new Outcome(fused.candidates(), quotas, finalTraces, false);
    }

    private ChannelOutcome runChannel(String name, RecallRequest request) {
        long started = System.nanoTime();
        try {
            List<RecallChannel.Candidate> result = channels.get(name).recall(request);
            // 通道返回 null 也按“空候选”处理，不抛 NPE；结果 copy 成不可变列表后带回。
            return new ChannelOutcome(result == null ? List.of() : List.copyOf(result),
                    (System.nanoTime() - started) / 1e6, null);
        } catch (Exception e) {
            // 异常在通道线程内被“收编”为 error 数据，而不是让 future.get 抛 ExecutionException：
            // 这样单个通道失败不会影响其他通道的结果收集，trace 里还能看到异常摘要。
            return new ChannelOutcome(List.of(), (System.nanoTime() - started) / 1e6, describe(e));
        }
    }

    private static List<Trace> orderedTraces(Map<String, Integer> quotas, Map<String, Trace> traces) {
        List<Trace> ordered = new ArrayList<>(quotas.size());
        for (String name : quotas.keySet()) {
            Trace trace = traces.get(name);
            if (trace != null) {
                ordered.add(trace);
            }
        }
        return ordered;
    }

    private static String describe(Throwable throwable) {
        // trace 里只放简短的异常类名+消息（最多 200 字符），避免响应体/日志被超长堆栈或大消息撑大。
        String text = throwable.getClass().getSimpleName()
                + (throwable.getMessage() == null ? "" : ": " + throwable.getMessage());
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    @PreDestroy
    public void shutdown() {
        // 容器关闭时中断仍在跑的通道线程；daemon 线程 + shutdownNow 双保险，避免测试/优雅停机卡住。
        executor.shutdownNow();
    }

    @Override
    public void close() {
        shutdown();
    }
}
