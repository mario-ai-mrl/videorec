package com.videorec.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videorec.config.VideoRecProperties;
import com.videorec.domain.Video;
import com.videorec.dto.RecommendResponse;
import com.videorec.ranking.RankingService;
import com.videorec.ranking.RerankService;
import com.videorec.recall.QuotaFuser;
import com.videorec.recall.RecallOrchestrator;
import com.videorec.recall.RecallRequest;
import com.videorec.repo.RecLogRepository;
import com.videorec.repo.UserHistoryRepository;
import com.videorec.support.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates one {@code /api/v1/recommend} request end to end:
 *
 * <pre>
 * validate -> load history / 7d watched set -> recall (parallel + timeouts + quota + merge)
 *          -> rank -> rerank / filter / diversify -> (fallback on any failure) -> rec_log
 * </pre>
 *
 * <p>Every response, including fallbacks, carries a requestId, and exactly one {@code rec_log} row
 * is written after the items are known. The fallback reasons are stable strings:
 * {@code missing_user}, {@code no_history}, {@code overall_timeout}, {@code recall_error},
 * {@code filtered_empty}, {@code internal_error}. A request that fails validation (HTTP 400) is
 * rejected before any of this runs and writes no rec_log row.</p>
 */
@Service
public class RecommendService {

    private static final Logger log = LoggerFactory.getLogger(RecommendService.class);
    private static final long DAY_SECONDS = 86_400L;

    private final VideoRecProperties properties;
    private final Clock clock;
    private final UserHistoryRepository historyRepository;
    private final RecallOrchestrator orchestrator;
    private final RankingService rankingService;
    private final RerankService rerankService;
    private final FallbackService fallbackService;
    private final RecLogRepository recLogRepository;
    private final ObjectMapper objectMapper;

    public RecommendService(VideoRecProperties properties, Clock clock,
                            UserHistoryRepository historyRepository, RecallOrchestrator orchestrator,
                            RankingService rankingService, RerankService rerankService,
                            FallbackService fallbackService, RecLogRepository recLogRepository,
                            ObjectMapper objectMapper) {
        this.properties = properties;
        this.clock = clock;
        this.historyRepository = historyRepository;
        this.orchestrator = orchestrator;
        this.rankingService = rankingService;
        this.rerankService = rerankService;
        this.fallbackService = fallbackService;
        this.recLogRepository = recLogRepository;
        this.objectMapper = objectMapper;
    }

    public RecommendResponse recommend(long userId, String scene, String device, Integer count) {
        if (userId <= 0) {
            throw new BadRequestException("INVALID_USER_ID", "userId must be a positive integer");
        }
        int requestedCount = count == null ? properties.getDefaultCount() : count;
        if (requestedCount < 1 || requestedCount > properties.getMaxCount()) {
            throw new BadRequestException("INVALID_COUNT",
                    "count must be between 1 and " + properties.getMaxCount());
        }
        String effectiveScene = tokenOrDefault(scene, "home", "INVALID_SCENE", "scene", properties.getAllowedScenes());
        String effectiveDevice = tokenOrDefault(device, "web", "INVALID_DEVICE", "device", properties.getAllowedDevices());

        long startNanos = System.nanoTime();
        String requestId = newRequestId();
        long nowEpochSec = clock.instant().getEpochSecond();

        boolean userExists = historyRepository.userExists(userId);
        long watchedSince = nowEpochSec - properties.getRerank().getWatchedWindowDays() * DAY_SECONDS;
        Set<Long> watched = userExists
                ? historyRepository.watchedSince(userId, properties.getRerank().getWatchedActionTypes(), watchedSince)
                : Set.of();
        List<RecallRequest.PositiveAction> positives = userExists
                ? historyRepository.recentPositive(userId,
                Math.max(properties.getItemcf().getSeedLimit(), properties.getTag().getHistoryLimit()))
                : List.of();

        boolean fallback = false;
        String fallbackReason = null;
        List<RecommendResponse.RecommendedItem> items = null;
        List<RecommendResponse.ChannelTrace> traces = List.of();

        if (!userExists) {
            fallback = true;
            fallbackReason = "missing_user";
        } else if (positives.isEmpty()) {
            fallback = true;
            fallbackReason = "no_history";
        } else {
            try {
                RecallRequest request = new RecallRequest(userId, nowEpochSec, positives);
                long deadlineNanos = startNanos
                        + TimeUnit.MILLISECONDS.toNanos(properties.getRecall().getOverallTimeoutMs());
                RecallOrchestrator.Outcome outcome = orchestrator.recall(request, deadlineNanos);
                traces = toTraces(outcome.traces());
                if (outcome.overallTimedOut()) {
                    fallback = true;
                    fallbackReason = "overall_timeout";
                } else if (outcome.traces().stream().noneMatch(t -> "ok".equals(t.status()))) {
                    fallback = true;
                    fallbackReason = "recall_error";
                } else {
                    List<RankingService.Ranked> ranked = rankingService.rank(outcome.fused(), nowEpochSec);
                    List<RankingService.Ranked> reranked = rerankService.rerank(ranked, watched, requestedCount);
                    if (reranked.isEmpty()) {
                        fallback = true;
                        fallbackReason = "filtered_empty";
                    } else {
                        items = toItems(reranked);
                    }
                }
            } catch (RuntimeException e) {
                log.error("Recommendation pipeline failed for user {}; returning hot fallback", userId, e);
                fallback = true;
                fallbackReason = "internal_error";
            }
        }

        if (fallback || items == null) {
            fallback = true;
            if (fallbackReason == null) {
                fallbackReason = "internal_error";
            }
            items = toFallbackItems(fallbackService.fallback(watched, requestedCount));
        }

        double costMs = round2((System.nanoTime() - startNanos) / 1e6);
        RecommendResponse response = new RecommendResponse(requestId, userId, effectiveScene, effectiveDevice, requestedCount,
                items.size(), fallback, fallbackReason, costMs, items, traces);
        persistRecLog(response, nowEpochSec);
        return response;
    }

    private static String tokenOrDefault(String value, String defaultValue, String code, String field,
                                         List<String> allowed) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if (!allowed.contains(trimmed)) {
            throw new BadRequestException(code, field + " must be one of " + allowed + " (got '" + trimmed + "')");
        }
        return trimmed;
    }

    private static List<RecommendResponse.ChannelTrace> toTraces(List<RecallOrchestrator.Trace> traces) {
        List<RecommendResponse.ChannelTrace> out = new ArrayList<>(traces.size());
        for (RecallOrchestrator.Trace trace : traces) {
            out.add(new RecommendResponse.ChannelTrace(trace.channel(), trace.quota(), trace.candidates(),
                    trace.selected(), trace.elapsedMs(), trace.timedOut(), trace.status(), trace.error()));
        }
        return out;
    }

    private List<RecommendResponse.RecommendedItem> toItems(List<RankingService.Ranked> reranked) {
        List<RecommendResponse.RecommendedItem> items = new ArrayList<>(reranked.size());
        int position = 1;
        for (RankingService.Ranked ranked : reranked) {
            Video video = ranked.video();
            QuotaFuser.FusedCandidate candidate = ranked.candidate();
            items.add(new RecommendResponse.RecommendedItem(position++, video.id(), video.title(), video.coverUrl(),
                    video.durationSec(), round4(ranked.finalScore()), candidate.primaryChannel(),
                    candidate.channels(), candidate.reason(), video.categoryId(), video.categoryName(),
                    video.authorId(), video.authorName()));
        }
        return items;
    }

    private List<RecommendResponse.RecommendedItem> toFallbackItems(List<FallbackService.FallbackItem> fallbackItems) {
        List<RecommendResponse.RecommendedItem> items = new ArrayList<>(fallbackItems.size());
        int position = 1;
        for (FallbackService.FallbackItem entry : fallbackItems) {
            Video video = entry.video();
            items.add(new RecommendResponse.RecommendedItem(position++, video.id(), video.title(), video.coverUrl(),
                    video.durationSec(), round4(entry.score()), "fallback_hot", List.of("fallback_hot"),
                    entry.reason(), video.categoryId(), video.categoryName(), video.authorId(), video.authorName()));
        }
        return items;
    }

    private void persistRecLog(RecommendResponse response, long nowEpochSec) {
        try {
            String itemsJson = objectMapper.writeValueAsString(response.items());
            String traceJson = objectMapper.writeValueAsString(response.channelTrace());
            recLogRepository.insert(response.requestId(), response.userId(), response.scene(), response.device(),
                    itemsJson, response.fallback(), response.fallbackReason(), response.costMs(), traceJson,
                    nowEpochSec);
        } catch (Exception e) {
            // Recommendation responses stay available even if the audit row cannot be written; the
            // failure is logged loudly so it is visible in operations and tests.
            log.error("Failed to persist rec_log row for request {}", response.requestId(), e);
        }
    }

    private static String newRequestId() {
        return "req_" + Long.toString(System.currentTimeMillis(), 36) + "_"
                + Long.toString(ThreadLocalRandom.current().nextLong(0x1000000L), 36);
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }
}
