package com.videorec.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videorec.config.VideoRecProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Loads the generated dataset CSVs into the H2 database on first start (or after the data has been
 * regenerated with a different reference clock).
 *
 * <p>Idempotent: when the database already holds the same dataset version the load is skipped.
 * A database that was generated for a different reference time is refused loudly instead of being
 * silently mixed with new CSVs. A partial load (for example after a crash) is detected by row-count
 * checks and reloaded from scratch. Original MovieLens data is never modified or needed here; the
 * bootstrap only reads the generated CSV files and {@code manifest.json} under
 * {@code videorec.data-dir}.</p>
 */
@Component
@Order(0)
public class DataBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataBootstrap.class);

    private record Column(String name, String sqlType) {
    }

    private record TableSpec(String table, String file, String countKey, List<Column> columns) {
    }

    private static final List<TableSpec> SPECS = List.of(
            new TableSpec("category", "categories.csv", "categories", List.of(
                    new Column("id", "INT"),
                    new Column("name", "VARCHAR"))),
            new TableSpec("app_user", "users.csv", "users", List.of(
                    new Column("id", "BIGINT"),
                    new Column("username", "VARCHAR"),
                    new Column("gender", "VARCHAR"),
                    new Column("age", "INT"),
                    new Column("occupation", "INT"),
                    new Column("tags", "VARCHAR"),
                    new Column("create_time", "BIGINT"))),
            new TableSpec("video", "videos.csv", "videos", List.of(
                    new Column("id", "BIGINT"),
                    new Column("title", "VARCHAR"),
                    new Column("category_id", "INT"),
                    new Column("tags", "VARCHAR"),
                    new Column("duration_sec", "INT"),
                    new Column("author_id", "BIGINT"),
                    new Column("author_name", "VARCHAR"),
                    new Column("cover_url", "VARCHAR"),
                    new Column("play_count", "BIGINT"),
                    new Column("like_count", "BIGINT"),
                    new Column("status", "TINYINT"),
                    new Column("blacklisted", "TINYINT"),
                    new Column("publish_time", "BIGINT"),
                    new Column("create_time", "BIGINT"))),
            new TableSpec("user_action", "user_actions.csv", "actions", List.of(
                    new Column("user_id", "BIGINT"),
                    new Column("video_id", "BIGINT"),
                    new Column("action_type", "INT"),
                    new Column("rating", "INT"),
                    new Column("play_duration_sec", "INT"),
                    new Column("scene", "VARCHAR"),
                    new Column("device", "VARCHAR"),
                    new Column("origin", "VARCHAR"),
                    new Column("create_time", "BIGINT"))),
            new TableSpec("item_similarity", "item_similarity.csv", "itemSimilarityPairs", List.of(
                    new Column("item_id", "BIGINT"),
                    new Column("similar_item_id", "BIGINT"),
                    new Column("score", "DOUBLE"),
                    new Column("cooccur", "INT"))),
            new TableSpec("hot_video", "hot_videos.csv", "hotVideos", List.of(
                    new Column("rank_no", "INT"),
                    new Column("video_id", "BIGINT"),
                    new Column("score", "DOUBLE"))));

    private final VideoRecProperties properties;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final BootstrapState state;

    public DataBootstrap(VideoRecProperties properties, JdbcTemplate jdbc, ObjectMapper objectMapper,
                         BootstrapState state) {
        this.properties = properties;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.state = state;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            if (!properties.getBootstrap().isEnabled()) {
                log.info("Dataset bootstrap is disabled (videorec.bootstrap.enabled=false)");
                return;
            }
            Path dataDir = Paths.get(properties.getDataDir()).toAbsolutePath().normalize();
            Path manifestPath = dataDir.resolve("manifest.json");
            if (!Files.isRegularFile(manifestPath)) {
                log.warn("No dataset manifest at {}. Run `python scripts/prepare_data.py` and restart; "
                        + "the API will serve an empty catalog until then.", manifestPath);
                return;
            }
            try {
                load(dataDir, manifestPath);
            } catch (RuntimeException e) {
                state.markFailed(e);
                throw e;
            }
        } finally {
            state.markReady();
        }
    }

    private void load(Path dataDir, Path manifestPath) {
        JsonNode manifest;
        try {
            manifest = objectMapper.readTree(manifestPath.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read dataset manifest " + manifestPath, e);
        }
        int schemaVersion = manifest.path("schemaVersion").asInt(-1);
        if (schemaVersion != 1) {
            throw new IllegalStateException("Unsupported dataset manifest schemaVersion " + schemaVersion
                    + " at " + manifestPath + " (this application understands version 1)");
        }
        long referenceEpoch = manifest.path("referenceEpochSeconds").asLong(0);
        if (referenceEpoch <= 0) {
            throw new IllegalStateException("Manifest " + manifestPath + " has no positive referenceEpochSeconds");
        }
        JsonNode counts = manifest.path("counts");
        Map<String, Long> expected = new LinkedHashMap<>();
        for (TableSpec spec : SPECS) {
            expected.put(spec.table(), counts.path(spec.countKey()).asLong(-1));
        }
        for (TableSpec spec : SPECS) {
            Path csv = dataDir.resolve(spec.file());
            if (!Files.isRegularFile(csv)) {
                throw new IllegalStateException("Dataset CSV missing: " + csv
                        + ". Run `python scripts/prepare_data.py` to regenerate .local/ then restart.");
            }
        }

        long existingVideos = count("video");
        String storedRef = storedReferenceEpoch();
        if (existingVideos > 0 && storedRef != null) {
            if (!storedRef.equals(Long.toString(referenceEpoch))) {
                throw new IllegalStateException("The H2 database at " + dataDir
                        + " was loaded for referenceEpochSeconds=" + storedRef + " but the manifest now says "
                        + referenceEpoch + ". Delete the `db` directory under " + dataDir
                        + " (or point videorec.data-dir elsewhere) and restart to reload the new dataset.");
            }
            if (isFullyLoaded(expected)) {
                log.info("Dataset already loaded (referenceEpochSeconds={}, videos={}); bootstrap skipped",
                        referenceEpoch, existingVideos);
                return;
            }
            log.warn("Existing database looks partially loaded (counts do not match manifest); reloading seed tables");
        } else if (existingVideos > 0) {
            log.warn("Existing database has seed rows but no stored reference epoch; reloading seed tables");
        }

        long started = System.nanoTime();
        log.info("Loading dataset from {} (referenceTime={}, {} actions, {} videos)...",
                dataDir, manifest.path("referenceTime").asText("?"), expected.get("user_action"), expected.get("video"));
        clearSeedTables();
        try {
            for (TableSpec spec : SPECS) {
                long tableStart = System.nanoTime();
                long inserted = loadTable(dataDir.resolve(spec.file()), spec);
                log.info("  loaded {} rows into {} in {} ms", inserted, spec.table(),
                        Math.round((System.nanoTime() - tableStart) / 1_000_000.0));
            }
            for (TableSpec spec : SPECS) {
                long actual = count(spec.table());
                long wanted = expected.get(spec.table());
                boolean ok = "user_action".equals(spec.table()) ? actual >= wanted : actual == wanted;
                if (wanted < 0 || !ok) {
                    throw new IllegalStateException("Post-load count mismatch for " + spec.table()
                            + ": expected " + wanted + " (or more for reported actions), found " + actual);
                }
            }
            Map<String, String> meta = new LinkedHashMap<>();
            meta.put("schemaVersion", Integer.toString(schemaVersion));
            meta.put("referenceEpochSeconds", Long.toString(referenceEpoch));
            meta.put("generator", manifest.path("generator").asText(""));
            meta.put("loadedAtEpochSeconds", Long.toString(System.currentTimeMillis() / 1000));
            for (Map.Entry<String, String> entry : meta.entrySet()) {
                jdbc.update("MERGE INTO meta (k, v) KEY (k) VALUES (?, ?)", entry.getKey(), entry.getValue());
            }
            log.info("Dataset load finished in {} ms (referenceEpochSeconds={})",
                    Math.round((System.nanoTime() - started) / 1_000_000.0), referenceEpoch);
        } catch (RuntimeException e) {
            log.error("Dataset load failed; clearing partially loaded seed tables", e);
            clearSeedTables();
            throw e;
        }
    }

    private boolean isFullyLoaded(Map<String, Long> expected) {
        for (TableSpec spec : SPECS) {
            long wanted = expected.get(spec.table());
            if (wanted < 0) {
                continue;
            }
            long actual = count(spec.table());
            boolean ok = "user_action".equals(spec.table()) ? actual >= wanted : actual == wanted;
            if (!ok) {
                log.info("Count check failed for {}: expected {}, found {}", spec.table(), wanted, actual);
                return false;
            }
        }
        return true;
    }

    private String storedReferenceEpoch() {
        List<String> values = jdbc.queryForList("SELECT v FROM meta WHERE k = 'referenceEpochSeconds'", String.class);
        return values.isEmpty() ? null : values.get(0);
    }

    private long loadTable(Path csvPath, TableSpec spec) {
        String columns = spec.columns().stream().map(Column::name).collect(Collectors.joining(", "));
        String select = spec.columns().stream()
                .map(c -> "CAST(\"" + c.name().toUpperCase(Locale.ROOT) + "\" AS " + c.sqlType() + ")")
                .collect(Collectors.joining(", "));
        String csvLiteral = csvPath.toString().replace('\\', '/').replace("'", "''");
        String sql = "INSERT INTO " + spec.table() + " (" + columns + ") SELECT " + select
                + " FROM CSVREAD('" + csvLiteral + "', NULL, 'charset=UTF-8')";
        jdbc.execute(sql);
        return count(spec.table());
    }

    private long count(String table) {
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return value == null ? 0 : value;
    }

    private void clearSeedTables() {
        List<String> tables = new ArrayList<>(List.of("hot_video", "item_similarity", "user_action", "video",
                "app_user", "category", "meta"));
        for (String table : tables) {
            jdbc.update("DELETE FROM " + table);
        }
    }
}
