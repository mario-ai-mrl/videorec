package com.videorec.recall;

import java.util.List;

/**
 * Per-request input to the recall channels: identity, the fixed demo "now" and the user's recent
 * positive actions, ordered newest first (already limited by the history query).
 *
 * <p><b>中文学习说明：</b>把通道需要的输入打包成一个不可变 record：用户 id、本次请求的“现在”
 * （演示时钟，来自固定 instant 或 manifest.referenceTime，<b>不是</b>系统时间，便于回放/测试可复现）、
 * 以及最近正反馈列表（最新在前，上游已按通道所需最大长度截断）。通道不去查库，只读内存快照 +
 * 这个请求对象，因此纯函数式、易测。{@code PositiveAction.createTime} 目前保留用于潜在的时间
 * 加权/调试，在线打分主要靠列表顺序做衰减。</p>
 */
public record RecallRequest(long userId, long nowEpochSec, List<PositiveAction> positives) {

    public record PositiveAction(long videoId, int actionType, long createTime) {
    }
}
