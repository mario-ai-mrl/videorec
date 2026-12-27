package com.videorec.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Read-side repository for {@code GET /api/v1/action/state}.
 *
 * <p><b>中文学习说明：</b>查询直接在 H2 的 {@code user_action} 上做聚合（GROUP BY），不把用户的
 * 全部历史行读到 Java 再处理；只取可恢复的 4/5/6，并按 video_id、action_type 排序，保证 Service
 * 组装出来的 actionTypes 是稳定升序。MAX(create_time) 留给 Service 按最近互动排序与回显。
 * (user_id, action_type, create_time) 索引可支撑按用户/动作类型的过滤与分组；这是一次只读查询，
 * 没有内存缓存，所以 POST /action/report 写入后立即能看到新状态。</p>
 */
@Repository
public class ActionStateRepository {

    private final JdbcTemplate jdbc;

    public ActionStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Distinct (video, stable action type) rows for one user; at most three per video. */
    public List<StateRow> positiveStates(long userId) {
        return jdbc.query(
                "SELECT video_id, action_type, MAX(create_time) AS last_action_time "
                        + "FROM user_action WHERE user_id = ? AND action_type IN (4, 5, 6) "
                        + "GROUP BY video_id, action_type ORDER BY video_id, action_type",
                (rs, rowNum) -> new StateRow(
                        rs.getLong("video_id"),
                        rs.getInt("action_type"),
                        rs.getLong("last_action_time")),
                userId);
    }

    /** One grouped row: a video and one of its stable action types. */
    public record StateRow(long videoId, int actionType, long lastActionTime) {
    }
}
