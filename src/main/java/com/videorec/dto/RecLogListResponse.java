package com.videorec.dto;

import java.util.List;

/**
 * Response of {@code GET /api/v1/rec/logs}.
 *
 * <p>中文：count = 本次响应里 logs 的条数（不是全表总数）；logs 按写入时间倒序（最新在前）。</p>
 */
public record RecLogListResponse(int count, List<RecLogSummary> logs) {
}
