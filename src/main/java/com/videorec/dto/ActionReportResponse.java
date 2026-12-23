package com.videorec.dto;

/** Acknowledgement returned after an action row was written to {@code user_action}. */
public record ActionReportResponse(
        long actionId,
        boolean accepted,
        long userId,
        long videoId,
        int actionType,
        String requestId,
        long createTime) {
}
