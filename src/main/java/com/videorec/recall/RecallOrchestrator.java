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
 */
@Component
public class RecallOrchestrator implements AutoCloseable {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    /**
     * Per-channel execution trace. {@code candidates} is how many candidates the channel returned;
     * {@code selected} is how many of them survived quota fusion and dedupe. {@code status} is one
     * of ok, timeout, error, rejected, skipped.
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

    public record Outcome(
            List<QuotaFuser.FusedCandidate> fused,
            Map<String, Integer> quotas,
            List<Trace> traces,
            boolean overallTimedOut) {
    }

    private record ChannelOutcome(List<RecallChannel.Candidate> candidates, double elapsedMs, String error) {
    }

    private final Map<String, RecallChannel> channels;
    private final QuotaFuser fuser;
    private final VideoRecProperties properties;
    private final ThreadPoolExecutor executor;

    public RecallOrchestrator(List<RecallChannel> channelList, QuotaFuser fuser, VideoRecProperties properties) {
        this.fuser = fuser;
        this.properties = properties;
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
        LinkedHashMap<String, Integer> quotas = fuser.allocate(
                properties.getRecall().getPoolSize(), properties.getRecall().getQuota());

        Map<String, Future<ChannelOutcome>> futures = new LinkedHashMap<>();
        Map<String, Long> submittedAt = new HashMap<>();
        Map<String, Trace> traces = new LinkedHashMap<>();
        boolean overallTimedOut = false;
        boolean interrupted = false;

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
                    traces.put(name, new Trace(name, quota, 0, 0, round2((System.nanoTime() - submitted) / 1e6),
                            "error", false, describe(e.getCause() == null ? e : e.getCause())));
                } catch (InterruptedException e) {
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
            return new ChannelOutcome(result == null ? List.of() : List.copyOf(result),
                    (System.nanoTime() - started) / 1e6, null);
        } catch (Exception e) {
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
        String text = throwable.getClass().getSimpleName()
                + (throwable.getMessage() == null ? "" : ": " + throwable.getMessage());
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public void close() {
        shutdown();
    }
}
