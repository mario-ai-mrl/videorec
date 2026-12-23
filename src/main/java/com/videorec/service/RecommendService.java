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
 *
 * <p><b>中文学习说明：</b>这个类是推荐系统的“总调度”，不负责某一路召回或打分，而是把一次请求按
 * “参数校验 → 读历史/已看 → 并行召回 → 排序 → 重排 → 兜底 → 落日志”串起来，并决定何时降级。
 * 阅读时抓住两条主线：一是 {@code fallbackReason} 的 6 种取值分别在哪个分支产生；二是哪些情况会
 * 跳过整个推荐链路（未知用户、没有正反馈）。注意 {@code rec_log} 是在结果确定后才写，参数错误（400）
 * 不会留下日志；而日志写入失败只记 ERROR、不会把正常推荐变成 500。</p>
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

    /**
     * 处理一次推荐请求。
     *
     * <p>中文学习提示：{@code items == null} 表示“正常链路没有产出结果”，随后统一在
     * {@code if (fallback || items == null)} 里用 {@link FallbackService} 补齐。各条失败分支只需设置
     * {@code fallback=true} 和原因，不必各自重复兜底逻辑。注意一旦走了兜底，{@code channelTrace}
     * 保留的是失败发生前的真实 trace（如果召回已执行）；{@code missing_user} / {@code no_history}
     * 在召回前就返回，所以 trace 为空。</p>
     *
     * @param userId 用户 id，必须为正
     * @param scene  场景；null/空白用默认 home，否则必须在 allowed-scenes 内
     * @param device 设备；null/空白用默认 web，否则必须在 allowed-devices 内
     * @param count  期望条数；null 用 default-count，必须落在 [1, max-count]
     */
    public RecommendResponse recommend(long userId, String scene, String device, Integer count) {
        // 参数校验放在最前面：非法请求直接抛 BadRequestException（映射为 400），不分配 requestId、不写 rec_log。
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

        // 计时从参数校验之后开始：400 参数错误不计入 costMs。costMs 会随响应返回并落 rec_log。
        long startNanos = System.nanoTime();
        // requestId 在入口处生成，后续响应、rec_log、行为上报都靠它归因到同一次推荐。
        String requestId = newRequestId();
        long nowEpochSec = clock.instant().getEpochSecond();

        // 每次请求都实时查 H2 的用户与历史，而不是把“用户画像/已看”缓存在内存里：
        // 上报接口只写库，下一次推荐必须立刻看到新行为（集成测试覆盖）。
        boolean userExists = historyRepository.userExists(userId);
        // 已看集合 = 近 7 天（可配）内 actionType 属于 3..7 的视频；曝光(1)/点击(2)不算“看过”。
        // 窗口用演示时钟的 nowEpochSec，而不是系统时间，测试和回放才能固定时间。
        long watchedSince = nowEpochSec - properties.getRerank().getWatchedWindowDays() * DAY_SECONDS;
        Set<Long> watched = userExists
                ? historyRepository.watchedSince(userId, properties.getRerank().getWatchedActionTypes(), watchedSince)
                : Set.of();
        // ItemCF 需要最近 20 个种子、标签通道需要最近 100 条历史；一次查询取两者所需的最大条数，
        // 两个通道再各自截取。positives 已经按时间倒序，并附带动作强度/评分，供下游做时间衰减。
        List<RecallRequest.PositiveAction> positives = userExists
                ? historyRepository.recentPositive(userId,
                Math.max(properties.getItemcf().getSeedLimit(), properties.getTag().getHistoryLimit()))
                : List.of();

        // 先声明兜底状态并以局部变量贯穿全流程：正常链路结束时 fallback=false、fallbackReason=null；
        // 任何一条降级只改这三个变量，最后统一收口调用 FallbackService。
        boolean fallback = false;
        String fallbackReason = null;
        List<RecommendResponse.RecommendedItem> items = null;
        List<RecommendResponse.ChannelTrace> traces = List.of();

        // 两类“前置兜底”不需要跑召回：用户不存在无法查历史；用户存在但没有任何正反馈（rating>=4）
        // 就没有个性化种子。宁可提前兜底，也不执行注定空结果的召回。
        if (!userExists) {
            fallback = true;
            fallbackReason = "missing_user";
        } else if (positives.isEmpty()) {
            fallback = true;
            fallbackReason = "no_history";
        } else {
            try {
                RecallRequest request = new RecallRequest(userId, nowEpochSec, positives);
                // 整体截止时间从请求入口（startNanos）起算，而不是从召回开始算：
                // 参数校验、查历史的耗时也占用这 120ms（可配）的预算，orchestrator 拿剩余预算分给各通道。
                long deadlineNanos = startNanos
                        + TimeUnit.MILLISECONDS.toNanos(properties.getRecall().getOverallTimeoutMs());
                RecallOrchestrator.Outcome outcome = orchestrator.recall(request, deadlineNanos);
                traces = toTraces(outcome.traces());
                // 读完 outcome 后只有四种走向：
                // 1) 整体超时 → overall_timeout（即使已有部分通道结果，也统一降级，避免不完整结果冒充正常结果）；
                // 2) 没有任何通道返回 ok → recall_error；
                // 3) 正常：rank → rerank（过滤/去重/限流/打散后可能为空）；
                // 4) 重排后为空 → filtered_empty（例如候选全部已看、或都被限额拦掉）。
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
                // 未预期异常兜底为 internal_error，并打 ERROR 日志。目的是推荐接口尽量不返回 500：
                // 即便排序/重排有 bug，也能给出热门结果。不要在这里吞掉日志，否则线上无法发现根因。
                log.error("Recommendation pipeline failed for user {}; returning hot fallback", userId, e);
                fallback = true;
                fallbackReason = "internal_error";
            }
        }

        // 统一兜底收口：不管前面哪种原因，都在这里真正取热门结果。把 watched 传进去，是为了让
        // FallbackService 在“未看过的热门不够 count 条”时才放宽已看限制，并在 reason 里标注。
        if (fallback || items == null) {
            fallback = true;
            if (fallbackReason == null) {
                fallbackReason = "internal_error";
            }
            items = toFallbackItems(fallbackService.fallback(watched, requestedCount));
        }

        // costMs 包含兜底取数，但不包含下面 persistRecLog 的写入耗时；对外保留 2 位小数。
        double costMs = round2((System.nanoTime() - startNanos) / 1e6);
        RecommendResponse response = new RecommendResponse(requestId, userId, effectiveScene, effectiveDevice, requestedCount,
                items.size(), fallback, fallbackReason, costMs, items, traces);
        persistRecLog(response, nowEpochSec);
        return response;
    }

    private static String tokenOrDefault(String value, String defaultValue, String code, String field,
                                         List<String> allowed) {
        // 空串/空白视为“没传”：例如 scene= 会用默认 home，而不是 400；非空才 trim 后校验白名单。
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
        // position 是“最终输出顺序”（从 1 开始），不是排序算法的输入；对外 score 四舍五入到 4 位，
        // 内部 finalScore 保留原值供调试与单测比较。recallChannel 是主来源（同分时 channel 顺序靠前的那路），
        // recallChannels 是全部命中来源，reason 来自主来源。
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
            // 中文：审计日志写入失败不能把正常推荐变成 500。响应照常返回，但必须打 ERROR 日志，避免静默丢审计。
            log.error("Failed to persist rec_log row for request {}", response.requestId(), e);
        }
    }

    private static String newRequestId() {
        // 36 进制当前毫秒 + 24 位随机数（0..0xFFFFFF）。只用于日志/归因的可读唯一标识，
        // 不是安全令牌，也不保证跨进程全局唯一（碰撞概率很低，足够本地 MVP 使用）。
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
