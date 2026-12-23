package com.videorec.dto;

/** One row of {@code rec_log}, without the bulky items / trace JSON blobs. */
public record RecLogSummary(
        String requestId,
        long userId,
        String scene,
        String device,
        int itemCount,
        boolean fallback,
        String fallbackReason,
        double costMs,
        long createTime) {
}
