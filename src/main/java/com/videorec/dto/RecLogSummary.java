package com.videorec.dto;

/**
 * One row of {@code rec_log}, without the bulky items / trace JSON blobs.
 *
 * <p>中文：列表接口只返回摘要，不把每条 20 个 item 的 items JSON 和完整的 channelTrace 带出来
 * （否则一次 20 条就能是几百 KB）。itemCount 是从 items JSON 解析出来的长度；fallbackReason 为
 * null 时 JSON 省略（non_null 配置）。</p>
 */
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
