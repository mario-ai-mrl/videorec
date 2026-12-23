package com.videorec.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistence for one {@code rec_log} row per recommendation response (requestId is the key).
 *
 * <p><b>中文学习说明：</b>`rec_log` 是推荐结果的审计/排查表：每次正常生成响应后写一行，记录
 * requestId（主键）、用户、场景、设备、items JSON、是否兜底/原因、costMs、channelTrace JSON、时间。
 * 为什么把 items 和 trace 存成 CLOB JSON 而不是关系表？读的时候一次取回、结构随算法演进不用改表；
 * 代价是 SQL 里不好按视频筛选（MVP 不做）。读取接口只取摘要并只返回 `limit` 条（最新在前），
 * 过滤 `userId` 时走 `idx_rec_log_user_time(user_id, create_time)`；无过滤时按 (create_time,
 * request_id) 倒序——注意 request_id 是主键，用于同秒内稳定排序。写入是单条 INSERT，不显式开事务。
 * `requestId` 碰撞会触发主键冲突（写入异常）——MVP 的 id 是 36 进制毫秒+随机，碰撞概率极低但未做
 * 重试；`RecommendService.persistRecLog` 会捕获异常并记 ERROR（响应仍返回）。</p>
 */
@Repository
public class RecLogRepository {

    /** 数据库行：itemsJson / channelTraceJson 是原始 JSON 字符串，由上层决定是否解析（列表接口只解析 items 长度）。 */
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
        // 参数化 INSERT；fallback 为 H2 BOOLEAN；fallbackReason 可为 null。所有 JSON 字符串在
        // Service 层用同一个 ObjectMapper 序列化，保证是合法 JSON（写入失败由调用方捕获并记日志）。
        jdbc.update(
                "INSERT INTO rec_log (request_id, user_id, scene, device, items, fallback, fallback_reason, "
                        + "cost_ms, channel_trace, create_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                requestId, userId, scene, device, itemsJson, fallback, fallbackReason, costMs,
                channelTraceJson, createTime);
    }

    /** Newest first; optionally restricted to one user. {@code limit} is caller-validated. */
    public List<Row> list(int limit, Long userId) {
        // 动态拼 SQL 的只有“要不要加 WHERE user_id = ?”这一处固定片段；值仍然全部用 ? 绑定。
        // 顺序固定 create_time DESC, request_id DESC；LIMIT 已由 RecLogService 校验为 1..100。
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
