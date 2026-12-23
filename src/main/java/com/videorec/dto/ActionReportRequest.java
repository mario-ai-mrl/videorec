package com.videorec.dto;

/**
 * Body of {@code POST /api/v1/action/report}. {@code userId}, {@code videoId} and {@code actionType}
 * are required; the rest are optional. {@code requestId} attributes the action to a previously
 * recommended request. Action types: 1 expose, 2 click, 3 play, 4 finish, 5 like, 6 favourite,
 * 7 share.
 */
public record ActionReportRequest(
        Long userId,
        Long videoId,
        Integer actionType,
        Integer rating,
        Integer playDurationSec,
        String scene,
        String device,
        String requestId) {
}
