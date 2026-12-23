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

/**
 * Read-side view over persisted recommendation logs, exposed by {@code GET /api/v1/rec/logs}.
 *
 * <p><b>中文学习说明：</b>这是“推荐可观测性”的读接口：只返回摘要（requestId、用户、场景、设备、
 * 条数、是否兜底及原因、costMs、时间），不把整段 items/trace JSON 暴露出来，避免响应过大/泄露过多。
 * {@code itemCount} 不是单独存的列，而是从 {@code rec_log.items} 的 CLOB JSON 里解析出的数组长度——
 * 所以这里有 try/catch：老数据/损坏的行只为 0，不让整个列表接口 500。{@code count} 是本次返回的
 * 条数（不是全表总数）；{@code limit} 默认 20、范围 1..100，{@code userId} 可选过滤。排序/过滤在
 * RecLogRepository 的 SQL 里（create_time DESC, request_id DESC，最新在前）。</p>
 */
@Service
public class RecLogService {

    private final RecLogRepository recLogRepository;
    private final ObjectMapper objectMapper;

    public RecLogService(RecLogRepository recLogRepository, ObjectMapper objectMapper) {
        this.recLogRepository = recLogRepository;
        this.objectMapper = objectMapper;
    }

    public RecLogListResponse list(Integer limit, Long userId) {
        // 默认 20 条；上限 100 防止一次拉爆内存/响应体。参数校验用 400 INVALID_LIMIT / INVALID_USER_ID。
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
            // 每条日志的 items 是一个 JSON 数组字符串（写入时由 RecommendService 序列化）。这里只需要条数，
            // 所以解析后取 size；如果某行不是数组/解析失败，按 0 条处理（防御损坏数据，不中断整个请求）。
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
