package com.videorec.dto;

import java.util.List;

/**
 * Response of {@code GET /api/v1/action/state}: the durable interaction state for one user.
 *
 * <p><b>中文学习说明：</b>这不是推荐结果，而是用户已经做过的稳定行为。只回传完播(4)、喜欢(5)、
 * 收藏(6)，不回传曝光/点击/播放这些容易重复发生的事件；同一个视频的多个状态合并进
 * {@code actionTypes}。{@code count} 是本次返回的 {@code items} 条数（按视频去重后的数量）。
 * {@code items} 按最近一次稳定行为时间倒序，方便“我的片单”直接展示；{@code lastActionTime}
 * 使用应用演示时钟的 epoch 秒。视频展示字段随条目返回，所以被推荐过滤掉或暂时下架的视频
 * 也能在记录里显示。</p>
 */
public record ActionStateResponse(
        long userId,
        int count,
        List<VideoState> items) {

    /** One video's recoverable interaction state. {@code actionTypes} is ascending and distinct. */
    public record VideoState(
            long videoId,
            String title,
            String coverUrl,
            int duration,
            String categoryName,
            String authorName,
            List<Integer> actionTypes,
            long lastActionTime) {
    }
}
