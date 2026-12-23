package com.videorec.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Types;

/**
 * Write-side repository for behaviour actions reported through {@code POST /api/v1/action/report}.
 *
 * <p><b>中文学习说明：</b>为什么不用一行 `jdbc.update(sql, args)`？因为接口要把数据库自增主键
 * `id` 返回给客户端，所以用 {@link GeneratedKeyHolder} + {@link PreparedStatement}，并在
 * `prepareStatement` 时传 `new String[]{"id"}` 告诉 H2：执行后把生成的 id 列返回。`rating` 与
 * `requestId` 允许为 null，必须显式 `setNull` 并带 SQL 类型（否则某些驱动无法推断 null 的类型）。
 * 整个方法只有一条 INSERT、无事务注解——单语句自动提交就是原子的；要写多表时才需要 `@Transactional`。
 * 注意<b>没有幂等/去重</b>：同一 requestId 多次上报会产生多行（requestId 只建了普通索引，不唯一）。
 * 所有输入都在这里通过 ? 绑定，不存在 SQL 字符串拼接注入。</p>
 */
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
        // ConnectionCallback 里准备带 RETURN_GENERATED_KEYS 的 PreparedStatement；参数顺序与 INSERT_SQL
        // 的 10 个占位符一一对应，改动时两处要一起改（编译器不会帮你核对顺序）。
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
            // 没有拿到主键说明驱动/表配置异常；抛错让事务/调用方失败，而不是返回 0 这种假 id。
            throw new IllegalStateException("Insert into user_action returned no generated id");
        }
        return key.longValue();
    }
}
