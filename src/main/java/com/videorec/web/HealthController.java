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

/** Lightweight readiness view: database counts, loaded catalog size and the demo clock. */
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
        this.storageType = datasourceUrl.startsWith("jdbc:h2:mem") ? "h2-mem" : "h2-file";
    }

    @GetMapping("/health")
    public HealthResponse health() {
        store.ensureLoaded();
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
