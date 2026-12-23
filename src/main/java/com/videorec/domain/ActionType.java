package com.videorec.domain;

import java.util.Set;

/**
 * Behaviour action types understood by the MVP. Seeds use 1..5 (mapped from MovieLens ratings);
 * 6 = favourite and 7 = share are report-only actions.
 *
 * <p><b>中文学习说明：</b>行为类型是闭集 1..7：1 曝光、2 点击、3 播放、4 完播、5 点赞、6 收藏、7 分享。
 * 每个动作有一个“兴趣强度”权重（见 {@code WEIGHTS}）：收藏 4 &gt; 点赞 3 = 分享 3 &gt; 完播 2 &gt;
 * 播放 1 &gt; 点击 0.5 &gt; 曝光 0.1。为什么这样定：收藏/点赞是强正反馈，播放只是弱信号，曝光几乎不
 * 提供偏好信息；ItemCF 种子权重和标签偏好累加都用这个权重，再乘以时间衰减。{@link #POSITIVE}
 * = {完播, 点赞, 收藏} 是“正反馈”的动作集合——在线 {@code UserHistoryRepository.recentPositive}
 * 的 SQL 里也写死了 {@code action_type IN (4,5,6)}（保持同步！改常量要改 SQL）。分享(7) 权重为 3，
 * 但不在正反馈集合里：当前它主要被算进“近 7 天已看”集合。曝光/点击也不进正反馈，但仍算已看/或
 * 仅作统计。想扩展 8/9 时，改这里所有表与注释、schema 的 CHECK 约束和测试。</p>
 */
public final class ActionType {

    public static final int EXPOSE = 1;
    public static final int CLICK = 2;
    public static final int PLAY = 3;
    public static final int FINISH = 4;
    public static final int LIKE = 5;
    public static final int FAVORITE = 6;
    public static final int SHARE = 7;

    /** Actions that express positive preference and therefore feed ItemCF / tag profiles. */
    public static final Set<Integer> POSITIVE = Set.of(FINISH, LIKE, FAVORITE);

    private static final double[] WEIGHTS = {0.0, 0.1, 0.5, 1.0, 2.0, 3.0, 4.0, 3.0};

    private ActionType() {
    }

    public static boolean isValid(int actionType) {
        return actionType >= 1 && actionType <= 7;
    }

    public static boolean isPositive(int actionType) {
        // 注意：POSITIVE 与 UserHistoryRepository.recentPositive 的 SQL IN (4,5,6) 是同一语义的两处表达。
        return POSITIVE.contains(actionType);
    }

    /** Interaction strength used by ItemCF seed weights and tag preference accumulation. */
    public static double weight(int actionType) {
        // 越界返回 0 而不是抛异常：调用方通常已校验，但这里保持纯函数、方便测试/扩展。
        return actionType >= 1 && actionType < WEIGHTS.length ? WEIGHTS[actionType] : 0.0;
    }
}
