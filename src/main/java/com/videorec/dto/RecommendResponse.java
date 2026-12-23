package com.videorec.dto;

import java.util.List;

/**
 * Response of {@code GET /api/v1/recommend}. {@code fallback=true} means the items come from the
 * hot-list fallback and {@code fallbackReason} explains why the normal pipeline was skipped or
 * failed. {@code channelTrace} is the per-channel recall execution trace for this request.
 *
 * <p><b>中文学习说明：</b>这是推荐接口的响应 DTO（Java record 只描述数据，不含逻辑）。字段分三组：
 * ① 请求回执：requestId、userId、scene、device、requestedCount（请求的条数）、count（实际返回条数，
 * 可能小于 requestedCount，如候选不足）；② 结果质量信号：fallback/fallbackReason/costMs/
 * channelTrace（每路召回配额/候选数/被选数/耗时/状态，排查“为什么这路没出结果”看这里）；
 * ③ items：每条含 position、video 元信息、score、主召回来源（recallChannel）与全部来源
 * （recallChannels）、中文 reason（“近 7 天全站热门 · 第 5 名”等，解释推荐理由）。
 * 注意 Jackson 配置 `default-property-inclusion: non_null`：值为 null 的字段（正常情况下 fallbackReason、
 * channelTrace 里的 error）不会出现在 JSON 里，客户端应按“字段可缺省”处理。record 的列表字段直接
 * 引用 service 构造的新 list——这里的契约是“响应对象不再被修改”，不要把它当可变 DTO 写入数据库。</p>
 */
public record RecommendResponse(
        String requestId,
        long userId,
        String scene,
        String device,
        int requestedCount,
        int count,
        boolean fallback,
        String fallbackReason,
        double costMs,
        List<RecommendedItem> items,
        List<ChannelTrace> channelTrace) {

    /** 一条推荐结果：position 从 1 开始，score 四舍五入到 4 位；recallChannels 是全部命中来源。 */
    public record RecommendedItem(
            int position,
            long videoId,
            String title,
            String coverUrl,
            int duration,
            double score,
            String recallChannel,
            List<String> recallChannels,
            String reason,
            long categoryId,
            String categoryName,
            long authorId,
            String authorName) {
    }

    /**
     * 单路召回的可观测信息。status ∈ ok/timeout/error/rejected；timedOut 是“该路是否超时”的布尔快捷字段；
     * error 只有在 status=error 时才有值（其它情况下 null 被序列化省略）。
     */
    public record ChannelTrace(
            String channel,
            int quota,
            int candidates,
            int selected,
            double elapsedMs,
            boolean timedOut,
            String status,
            String error) {
    }
}
