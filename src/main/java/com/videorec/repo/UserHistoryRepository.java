package com.videorec.repo;

import com.videorec.recall.RecallRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Read-side queries over the user history stored in {@code user_action}. */
@Repository
public class UserHistoryRepository {

    private final JdbcTemplate jdbc;

    public UserHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean userExists(long userId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id = ?", Integer.class, userId);
        return count != null && count > 0;
    }

    /** Newest positive actions (finish / like / favourite) first, at most {@code limit}. */
    public List<RecallRequest.PositiveAction> recentPositive(long userId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.query(
                "SELECT video_id, action_type, create_time FROM user_action "
                        + "WHERE user_id = ? AND action_type IN (4, 5, 6) "
                        + "ORDER BY create_time DESC, id DESC LIMIT ?",
                (rs, rowNum) -> new RecallRequest.PositiveAction(
                        rs.getLong("video_id"), rs.getInt("action_type"), rs.getLong("create_time")),
                userId, limit);
    }

    /**
     * Videos the user "watched" since {@code sinceEpochSec} (inclusive). Action types come from
     * {@code videorec.rerank.watched-action-types} (default play / finish / like / favourite / share).
     */
    public Set<Long> watchedSince(long userId, Collection<Integer> actionTypes, long sinceEpochSec) {
        if (actionTypes == null || actionTypes.isEmpty()) {
            return Set.of();
        }
        String placeholders = String.join(",", actionTypes.stream().map(t -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(actionTypes);
        args.add(sinceEpochSec);
        List<Long> ids = jdbc.query(
                "SELECT DISTINCT video_id FROM user_action WHERE user_id = ? AND action_type IN ("
                        + placeholders + ") AND create_time >= ?",
                (rs, rowNum) -> rs.getLong("video_id"), args.toArray());
        return new LinkedHashSet<>(ids);
    }
}
