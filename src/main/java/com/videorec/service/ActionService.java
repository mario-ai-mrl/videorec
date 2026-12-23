package com.videorec.service;

import com.videorec.config.VideoRecProperties;
import com.videorec.data.InMemoryStore;
import com.videorec.domain.ActionType;
import com.videorec.dto.ActionReportRequest;
import com.videorec.dto.ActionReportResponse;
import com.videorec.repo.ActionRepository;
import com.videorec.repo.UserHistoryRepository;
import com.videorec.support.BadRequestException;
import com.videorec.support.NotFoundException;
import org.springframework.stereotype.Service;

import java.time.Clock;

/**
 * Validates and persists behaviour actions reported by the client. Writes go straight to H2
 * {@code user_action} with {@code origin = 'report'}; the in-memory read model is not mutated, so a
 * newly reported action affects the next recommendation as soon as it is read from the database
 * (seed histories and watched sets are SQL queries, not cached).
 */
@Service
public class ActionService {

    private final ActionRepository actionRepository;
    private final UserHistoryRepository historyRepository;
    private final InMemoryStore store;
    private final VideoRecProperties properties;
    private final Clock clock;

    public ActionService(ActionRepository actionRepository, UserHistoryRepository historyRepository,
                         InMemoryStore store, VideoRecProperties properties, Clock clock) {
        this.actionRepository = actionRepository;
        this.historyRepository = historyRepository;
        this.store = store;
        this.properties = properties;
        this.clock = clock;
    }

    public ActionReportResponse report(ActionReportRequest request) {
        if (request == null) {
            throw new BadRequestException("BAD_REQUEST", "Request body is required");
        }
        Long userId = request.userId();
        if (userId == null || userId <= 0) {
            throw new BadRequestException("INVALID_USER_ID", "userId is required and must be a positive integer");
        }
        Long videoId = request.videoId();
        if (videoId == null || videoId <= 0) {
            throw new BadRequestException("INVALID_VIDEO_ID", "videoId is required and must be a positive integer");
        }
        Integer actionType = request.actionType();
        if (actionType == null || !ActionType.isValid(actionType)) {
            throw new BadRequestException("INVALID_ACTION_TYPE",
                    "actionType is required and must be one of 1..7 (expose, click, play, finish, like, favorite, share)");
        }
        Integer rating = request.rating();
        if (rating != null && (rating < 1 || rating > 5)) {
            throw new BadRequestException("INVALID_RATING", "rating must be between 1 and 5 when provided");
        }
        Integer playDurationSec = request.playDurationSec();
        if (playDurationSec != null && playDurationSec < 0) {
            throw new BadRequestException("INVALID_PLAY_DURATION", "playDurationSec must be >= 0 when provided");
        }
        String scene = tokenOrDefault(request.scene(), "home", "INVALID_SCENE", "scene",
                properties.getAllowedScenes());
        String device = tokenOrDefault(request.device(), "web", "INVALID_DEVICE", "device",
                properties.getAllowedDevices());
        String requestId = request.requestId();
        if (requestId != null) {
            requestId = requestId.trim();
            if (requestId.isEmpty()) {
                requestId = null;
            } else if (requestId.length() > 64) {
                throw new BadRequestException("INVALID_REQUEST_ID", "requestId must be at most 64 characters");
            }
        }
        if (!historyRepository.userExists(userId)) {
            throw new NotFoundException("USER_NOT_FOUND", "User " + userId + " does not exist");
        }
        if (store.video(videoId) == null) {
            throw new NotFoundException("VIDEO_NOT_FOUND", "Video " + videoId + " does not exist");
        }

        long now = clock.instant().getEpochSecond();
        long actionId = actionRepository.insert(userId, videoId, actionType, rating,
                playDurationSec == null ? 0 : playDurationSec, scene, device, requestId, "report", now);
        return new ActionReportResponse(actionId, true, userId, videoId, actionType, requestId, now);
    }

    static String tokenOrDefault(String value, String defaultValue, String code, String field, java.util.List<String> allowed) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if (!allowed.contains(trimmed)) {
            throw new BadRequestException(code, field + " must be one of " + allowed + " (got '" + trimmed + "')");
        }
        return trimmed;
    }
}
