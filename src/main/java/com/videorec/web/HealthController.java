package com.videorec.web;

import com.videorec.data.InMemoryStore;
import com.videorec.dto.HealthResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Lightweight readiness view: database counts, loaded catalog size and the demo clock.
 *
 * <p><b>中文学习说明：</b>这个接口是“数据是否就绪”的快速自检（benchmark 也会先调它取环境快照）。
 * 它直接查 H2 的 COUNT（users/actions）和内存快照（videos/hot/similarity）；similarityRows 用
 * `allVideos().stream().mapToInt(v -> similar(v.id()).size()).sum()` 统计（注意是一次内存遍历，
 * 与 DataBootstrap 校验的表行数未必相等：快照里已丢弃端点不存在的相似边）。storage 由 DataSource URL
 * 推导：内存库 h2-mem、文件库 h2-file。`@Value("${spring.datasource.url:}")` 是构造器参数注入——
 * 有默认值 "" 防止未配置时占位符解析失败；h2-mem 的字符串前缀判断足以覆盖测试配置的 URL。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    private final JdbcTemplate jdbc;
    private final InMemoryStore store;
    private final Clock clock;
    private final String storageType;

    public HealthController(JdbcTemplate jdbc, InMemoryStore store, Clock clock,
                            @Value("${spring.datasource.url:}") String datasourceUrl) {
        this.jdbc = jdbc;
        this.store = store;
        this.clock = clock;
        // 仅用于在响应里标明当前存储形态；不参与连接/健康判定。测试用 mem URL → "h2-mem"，
        // 默认 file URL → "h2-file"。
        this.storageType = datasourceUrl.startsWith("jdbc:h2:mem") ? "h2-mem" : "h2-file";
    }

    @GetMapping("/health")
    public HealthResponse health() {
        // ensureLoaded()：若 DataBootstrap 还在加载会在这里等它（BootstrapState），不会读到半套数据。
        store.ensureLoaded();
        // queryForList 返回 List<Long> 是为了对 null 安全：COUNT 一定有一行，但取 get(0) 前判空更稳。
        List<Long> users = jdbc.queryForList("SELECT COUNT(*) FROM app_user", Long.class);
        List<Long> actions = jdbc.queryForList("SELECT COUNT(*) FROM user_action", Long.class);
        int similarityRows = store.allVideos().stream().mapToInt(v -> store.similar(v.id()).size()).sum();
        long epoch = clock.instant().getEpochSecond();
        return new HealthResponse(
                "UP",
                "videorec",
                "0.1.0",
                epoch,
                Instant.ofEpochSecond(epoch).toString(),
                store.allVideos().size(),
                users.isEmpty() ? 0 : users.get(0),
                actions.isEmpty() ? 0 : actions.get(0),
                store.hotEntries().size(),
                similarityRows,
                storageType);
    }
}
