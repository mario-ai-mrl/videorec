package com.videorec.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videorec.dto.RecLogListResponse;
import com.videorec.dto.RecLogSummary;
import com.videorec.repo.RecLogRepository;
import com.videorec.support.BadRequestException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/** Read-side view over persisted recommendation logs, exposed by {@code GET /api/v1/rec/logs}. */
@Service
public class RecLogService {

    private final RecLogRepository recLogRepository;
    private final ObjectMapper objectMapper;

    public RecLogService(RecLogRepository recLogRepository, ObjectMapper objectMapper) {
        this.recLogRepository = recLogRepository;
        this.objectMapper = objectMapper;
    }

    public RecLogListResponse list(Integer limit, Long userId) {
        int effectiveLimit = limit == null ? 20 : limit;
        if (effectiveLimit < 1 || effectiveLimit > 100) {
            throw new BadRequestException("INVALID_LIMIT", "limit must be between 1 and 100");
        }
        if (userId != null && userId <= 0) {
            throw new BadRequestException("INVALID_USER_ID", "userId must be a positive integer");
        }
        List<RecLogRepository.Row> rows = recLogRepository.list(effectiveLimit, userId);
        List<RecLogSummary> logs = new ArrayList<>(rows.size());
        for (RecLogRepository.Row row : rows) {
            int itemCount = 0;
            try {
                JsonNode items = objectMapper.readTree(row.itemsJson());
                if (items != null && items.isArray()) {
                    itemCount = items.size();
                }
            } catch (Exception e) {
                // Only rows written by this service are expected here; a corrupted CLOB reports 0 items.
                itemCount = 0;
            }
            logs.add(new RecLogSummary(row.requestId(), row.userId(), row.scene(), row.device(),
                    itemCount, row.fallback(), row.fallbackReason(), row.costMs(), row.createTime()));
        }
        return new RecLogListResponse(logs.size(), logs);
    }
}
