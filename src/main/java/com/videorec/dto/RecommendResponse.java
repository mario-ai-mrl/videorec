package com.videorec.dto;

import java.util.List;

/**
 * Response of {@code GET /api/v1/recommend}. {@code fallback=true} means the items come from the
 * hot-list fallback and {@code fallbackReason} explains why the normal pipeline was skipped or
 * failed. {@code channelTrace} is the per-channel recall execution trace for this request.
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
