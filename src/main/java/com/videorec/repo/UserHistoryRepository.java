package com.videorec.repo;

import com.videorec.recall.RecallRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Read-side queries over the user history stored in {@code user_action}.
 *
 * <p><b>中文学习说明：</b>这是推荐链路每次请求都会用到的“实时”部分：用户是否存在、最近的
 * 正反馈种子、近 7 天已看。这里<b>不做内存缓存</b>，直接查 H2——正因为如此，`POST /action/report`
 * 成功后下一次推荐立即能感知（集成测试验证）。查询都参数化（PreparedStatement 占位符），不拼接
 * 用户输入。`schema.sql` 为 `user_action` 建了 (user_id, create_time) 与 (user_id, action_type,
 * create_time) 索引，Watched/Positive 查询能走索引；数据量继续增长时这两条 SQL 的延迟会成为瓶颈
 * （见 README 局限）。返回类型尽量是 Java record，调用方只读。</p>
 */
@Repository
public class UserHistoryRepository {

    private final JdbcTemplate jdbc;

    public UserHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean userExists(long userId) {
        // 只需 bool；MVP 的 app_user 6040 行量级，COUNT(*) 走主键很快。
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id = ?", Integer.class, userId);
        return count != null && count > 0;
    }

    /** Newest positive actions (finish / like / favourite) first, at most {@code limit}. */
    public List<RecallRequest.PositiveAction> recentPositive(long userId, int limit) {
        // 正反馈 = 完播(4)/点赞(5)/收藏(6)。这里是常量集合“硬编码”在 SQL 里，与 ActionType.POSITIVE
        // 是同一语义的两处表达（改了常量必须同步改这里，否则种子和已看定义会不一致）。
        // ORDER BY create_time DESC, id DESC：同一秒内多条行为也有确定顺序（ItemCF 的种子名次依赖它）。
        // LIMIT 由调用方传入（itemcf 20 / tag 100 取较大值）；<=0 直接返回空，避免非法 LIMIT。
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
        // 动态占位符数量来自“可配置的动作类型列表”（管理员配置，不是用户输入），每个值仍用 ? 绑定。
        // >= 是含边界：恰好 7 天前的行为算已看。DISTINCT 去重（同一视频多次播放/点赞）。
        // 返回 LinkedHashSet 保持视频 id 的稳定迭代顺序（确定性输出/测试友好）。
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
