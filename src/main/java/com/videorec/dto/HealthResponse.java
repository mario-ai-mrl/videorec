package com.videorec.dto;

/** Response of {@code GET /api/v1/health}; counts come from the live H2 database / loaded catalog. */
public record HealthResponse(
        String status,
        String service,
        String version,
        long clockEpochSeconds,
        String clockIso,
        int videos,
        long users,
        long actions,
        int hotVideos,
        int similarityRows,
        String storage) {
}
