package com.videorec.dto;

import java.util.List;

/** Response of {@code GET /api/v1/rec/logs}. */
public record RecLogListResponse(int count, List<RecLogSummary> logs) {
}
