package com.videorec.service;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.ActionType;
import com.videorec.domain.Video;
import com.videorec.dto.ActionReportRequest;
import com.videorec.dto.ActionReportResponse;
import com.videorec.dto.ActionStateResponse;
import com.videorec.repo.ActionRepository;
import com.videorec.repo.ActionStateRepository;
import com.videorec.repo.UserHistoryRepository;
import com.videorec.support.BadRequestException;
import com.videorec.support.NotFoundException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates and persists behaviour actions reported by the client. Writes go straight to H2
 * {@code user_action} with {@code origin = 'report'}; the in-memory read model is not mutated, so a
 * newly reported action affects the next recommendation as soon as it is read from the database
 * (seed histories and watched sets are SQL queries, not cached).
 *
 * <p><b>中文学习说明：</b>这是写入侧（行为上报）的入口。要点有三：1) <b>只写 H2，不改内存快照</b>——
 * 推荐请求每次都会用 SQL 现查“最近正反馈”和“近 7 天已看”，所以上报成功后下一次推荐立刻会用到
 * 新行为（集成测试有覆盖）；而视频目录/相似度/热榜是启动时加载的快照，不受上报影响。2) <b>校验
 * 顺序</b>：先做不查库的字段校验（400 + 具体 code），再查用户、视频是否存在（404），最后 INSERT；
 * 这样便宜的错误先被拒，且每个错误都有稳定 code 供客户端区分。3) <b>没有幂等去重</b>：同一个
 * requestId 重复上报会插入多行（MVP 取舍）；requestId 仅做归因，不验证它是否属于该用户/某次真实
 * 推荐。所有写入的 origin 固定为 {@code report}，与离线种子行区分。</p>
 */
@Service
public class ActionService {

    private final ActionRepository actionRepository;
    private final ActionStateRepository actionStateRepository;
    private final UserHistoryRepository historyRepository;
    private final InMemoryStore store;
    private final VideoRecProperties properties;
    private final Clock clock;

    public ActionService(ActionRepository actionRepository, ActionStateRepository actionStateRepository,
                         UserHistoryRepository historyRepository, InMemoryStore store,
                         VideoRecProperties properties, Clock clock) {
        this.actionRepository = actionRepository;
        this.actionStateRepository = actionStateRepository;
        this.historyRepository = historyRepository;
        this.store = store;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 校验并保存一条行为上报，返回生成的 actionId 与演示时钟时间。
     *
     * <p>中文：成功响应 {@code accepted=true} 表示已落库（不是“已计入实时模型”——模型没有实时状态）。
     * 失败时抛 {@link BadRequestException}（400）或 {@link NotFoundException}（404），由全局异常处理器
     * 转成统一的 {@code {code,message}} 错误体。</p>
     */
    public ActionReportResponse report(ActionReportRequest request) {
        // 请求体缺失/不是合法 JSON 时，Spring 可能传 null 或在上层就抛 HttpMessageNotReadableException；
        // 这里兜 null（服务被直接调用时也要给出清晰 400）。
        if (request == null) {
            throw new BadRequestException("BAD_REQUEST", "Request body is required");
        }
        // 必填数值字段：为 null 或非正是 400，而不是 500 或静默忽略该字段。
        Long userId = request.userId();
        if (userId == null || userId <= 0) {
            throw new BadRequestException("INVALID_USER_ID", "userId is required and must be a positive integer");
        }
        Long videoId = request.videoId();
        if (videoId == null || videoId <= 0) {
            throw new BadRequestException("INVALID_VIDEO_ID", "videoId is required and must be a positive integer");
        }
        Integer actionType = request.actionType();
        // 动作类型是闭集 1..7（见 ActionType），未知值拒绝而不是按 0 处理。
        if (actionType == null || !ActionType.isValid(actionType)) {
            throw new BadRequestException("INVALID_ACTION_TYPE",
                    "actionType is required and must be one of 1..7 (expose, click, play, finish, like, favorite, share)");
        }
        Integer rating = request.rating();
        // rating 可选：提供时必须 1..5。它由客户端自己报，和由 rating 派生的种子行为不是同一来源。
        if (rating != null && (rating < 1 || rating > 5)) {
            throw new BadRequestException("INVALID_RATING", "rating must be between 1 and 5 when provided");
        }
        Integer playDurationSec = request.playDurationSec();
        // 播放时长可选；负值不合法，null 在落库时按 0 存（schema 非空）。
        if (playDurationSec != null && playDurationSec < 0) {
            throw new BadRequestException("INVALID_PLAY_DURATION", "playDurationSec must be >= 0 when provided");
        }
        String scene = tokenOrDefault(request.scene(), "home", "INVALID_SCENE", "scene",
                properties.getAllowedScenes());
        String device = tokenOrDefault(request.device(), "web", "INVALID_DEVICE", "device",
                properties.getAllowedDevices());
        String requestId = request.requestId();
        // requestId 可选：先 trim；空串当没传（null）；超过 64 字符拒绝（避免越界/滥用 CLOB 索引）。
        // 不校验它是否真的对应一次推荐响应——上报和推荐是解耦的，日志关联靠这个字段人工/SQL 核对。
        if (requestId != null) {
            requestId = requestId.trim();
            if (requestId.isEmpty()) {
                requestId = null;
            } else if (requestId.length() > 64) {
                throw new BadRequestException("INVALID_REQUEST_ID", "requestId must be at most 64 characters");
            }
        }
        if (!historyRepository.userExists(userId)) {
            // 存在性检查用 app_user 表；未知用户 404，不自动建用户（MVP 用户来自种子数据）。
            throw new NotFoundException("USER_NOT_FOUND", "User " + userId + " does not exist");
        }
        if (store.video(videoId) == null) {
            // 视频存在性从内存目录查（启动时加载）；不校验是否在架——用户可能看完后视频才下架，
            // 行为仍应能补报。这里只防“完全未知的 videoId”。
            throw new NotFoundException("VIDEO_NOT_FOUND", "Video " + videoId + " does not exist");
        }

        // 时间用演示时钟（可固定），不取系统时间：数据/测试/回放的时间轴一致；playDurationSec 未传按 0。
        long now = clock.instant().getEpochSecond();
        long actionId = actionRepository.insert(userId, videoId, actionType, rating,
                playDurationSec == null ? 0 : playDurationSec, scene, device, requestId, "report", now);
        return new ActionReportResponse(actionId, true, userId, videoId, actionType, requestId, now);
    }

    /**
     * Returns the durable interaction state for one user: finish(4), like(5), favorite(6).
     *
     * <p><b>中文学习说明：</b>写接口 POST /action/report 会把行为落入 user_action；此读接口按
     * userId 把「完播 / 喜欢 / 收藏」重新聚合成每个视频一组状态。曝光/点击/播放不在结果里，
     * 因为它们是可重复的事件，不是应该跨刷新保留的按钮状态。查询不读缓存，上报成功后立即生效；
     * 推荐列表因“近 7 天已看”过滤掉某视频，也不会让它从这份状态里消失。返回项附带视频展示
     * 字段，按最近一次稳定行为时间倒序、同一时间按 videoId 升序，前端可以直接渲染“我的片单”。</p>
     */
    public ActionStateResponse state(long userId) {
        if (userId <= 0) {
            throw new BadRequestException("INVALID_USER_ID", "userId must be a positive integer");
        }
        if (!historyRepository.userExists(userId)) {
            throw new NotFoundException("USER_NOT_FOUND", "User " + userId + " does not exist");
        }

        Map<Long, MutableState> statesByVideo = new LinkedHashMap<>();
        for (ActionStateRepository.StateRow row : actionStateRepository.positiveStates(userId)) {
            MutableState state = statesByVideo.computeIfAbsent(row.videoId(), ignored -> new MutableState());
            state.actionTypes.add(row.actionType());
            state.lastActionTime = Math.max(state.lastActionTime, row.lastActionTime());
        }

        List<ActionStateResponse.VideoState> items = new ArrayList<>(statesByVideo.size());
        for (Map.Entry<Long, MutableState> entry : statesByVideo.entrySet()) {
            Video video = store.video(entry.getKey());
            if (video == null) {
                // Foreign keys and ActionService.report make this unreachable for valid data; skip
                // defensively rather than fail the whole list on an orphaned history row.
                continue;
            }
            MutableState state = entry.getValue();
            items.add(new ActionStateResponse.VideoState(
                    video.id(), video.title(), video.coverUrl(), video.durationSec(),
                    video.categoryName(), video.authorName(),
                    List.copyOf(state.actionTypes), state.lastActionTime));
        }
        items.sort(Comparator.comparingLong(ActionStateResponse.VideoState::lastActionTime)
                .reversed().thenComparingLong(ActionStateResponse.VideoState::videoId));
        return new ActionStateResponse(userId, items.size(), items);
    }

    /** Mutable accumulator local to one state() call; never shared beyond the request. */
    private static final class MutableState {
        private final List<Integer> actionTypes = new ArrayList<>(3);
        private long lastActionTime = Long.MIN_VALUE;
    }

    /**
     * 空值/空白→默认值；非空 trim 后必须在白名单内，否则抛带具体 code 的 400。
     *
     * <p>中文：与 RecommendService 里的同名助手规则一致（但错误 code 不同：INVALID_SCENE/INVALID_DEVICE）；
     * 这是写入口的校验，保持两个接口对 scene/device 的接受范围一致，都来自同一个配置。</p>
     */
    static String tokenOrDefault(String value, String defaultValue, String code, String field, java.util.List<String> allowed) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if (!allowed.contains(trimmed)) {
            throw new BadRequestException(code, field + " must be one of " + allowed + " (got '" + trimmed + "')");
        }
        return trimmed;
    }
}
