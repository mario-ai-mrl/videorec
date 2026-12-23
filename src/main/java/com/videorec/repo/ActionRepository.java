package com.videorec.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Types;

/** Write-side repository for behaviour actions reported through {@code POST /api/v1/action/report}. */
@Repository
public class ActionRepository {

    private static final String INSERT_SQL =
            "INSERT INTO user_action (user_id, video_id, action_type, rating, play_duration_sec, "
                    + "scene, device, request_id, origin, create_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;

    public ActionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts one action and returns its generated id. {@code requestId} may be null. */
    public long insert(long userId, long videoId, int actionType, Integer rating, int playDurationSec,
                       String scene, String device, String requestId, String origin, long createTime) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(INSERT_SQL, new String[]{"id"});
            ps.setLong(1, userId);
            ps.setLong(2, videoId);
            ps.setInt(3, actionType);
            if (rating == null) {
                ps.setNull(4, Types.INTEGER);
            } else {
                ps.setInt(4, rating);
            }
            ps.setInt(5, playDurationSec);
            ps.setString(6, scene);
            ps.setString(7, device);
            if (requestId == null) {
                ps.setNull(8, Types.VARCHAR);
            } else {
                ps.setString(8, requestId);
            }
            ps.setString(9, origin);
            ps.setLong(10, createTime);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Insert into user_action returned no generated id");
        }
        return key.longValue();
    }
}
