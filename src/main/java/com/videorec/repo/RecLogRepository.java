package com.videorec.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

/** Persistence for one {@code rec_log} row per recommendation response (requestId is the key). */
@Repository
public class RecLogRepository {

    public record Row(
            String requestId,
            long userId,
            String scene,
            String device,
            String itemsJson,
            boolean fallback,
            String fallbackReason,
            double costMs,
            String channelTraceJson,
            long createTime) {
    }

    private final JdbcTemplate jdbc;

    public RecLogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String requestId, long userId, String scene, String device, String itemsJson,
                       boolean fallback, String fallbackReason, double costMs, String channelTraceJson,
                       long createTime) {
        jdbc.update(
                "INSERT INTO rec_log (request_id, user_id, scene, device, items, fallback, fallback_reason, "
                        + "cost_ms, channel_trace, create_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                requestId, userId, scene, device, itemsJson, fallback, fallbackReason, costMs,
                channelTraceJson, createTime);
    }

    /** Newest first; optionally restricted to one user. {@code limit} is caller-validated. */
    public List<Row> list(int limit, Long userId) {
        String base = "SELECT request_id, user_id, scene, device, items, fallback, fallback_reason, cost_ms, "
                + "channel_trace, create_time FROM rec_log ";
        List<Object> args = new ArrayList<>();
        if (userId != null) {
            base += "WHERE user_id = ? ";
            args.add(userId);
        }
        base += "ORDER BY create_time DESC, request_id DESC LIMIT ?";
        args.add(limit);
        return jdbc.query(base, (rs, rowNum) -> new Row(
                rs.getString("request_id"),
                rs.getLong("user_id"),
                rs.getString("scene"),
                rs.getString("device"),
                rs.getString("items"),
                rs.getBoolean("fallback"),
                rs.getString("fallback_reason"),
                rs.getDouble("cost_ms"),
                rs.getString("channel_trace"),
                rs.getLong("create_time")), args.toArray());
    }
}
