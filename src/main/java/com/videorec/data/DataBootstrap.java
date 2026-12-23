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
 *
 * <p><b>中文学习说明：</b>这是启动时的“数据装载器”：`ApplicationRunner` 在 Spring 容器就绪后、
 * 开始接真正的推荐请求前（配合 {@link BootstrapState} 的 latch 挡住早到请求）把 `prepare_data.py`
 * 生成的 CSV 灌进 H2。为什么用 H2 的 `CSVREAD` 而不是 Java 逐行 INSERT？一行 SQL 就能让数据库
 * 自己批量读 CSV，加载 100 万行只要十几秒、代码也短；代价是这段 SQL 与 H2 方言绑定（换 MySQL
 * 要换成 `LOAD DATA`），并且 CSV 的列名会被 H2 读成大写——所以 SELECT 里必须写
 * `CAST("COLUMN" AS 类型)`（列名加双引号且大写）。路径里的反斜杠要转 `/`、单引号要翻倍转义，
 * 否则 Windows 路径/特殊字符会破坏 SQL 字符串。幂等策略：数据库的 meta 表记住 referenceEpochSeconds
 * 和各表行数；同一个数据集且行数匹配就跳过加载；reference 时间不同则<b>直接报错拒绝启动</b>——
 * 宁可不启动，也不要把两套时间轴的数据混在一起。加载失败或检测到“上次只装了一半”时清空种子表
 * 重装。注意 `clearSeedTables()` 会连 `user_action` 里的在线上报行一起删（这是重置行为）且不清
 * `rec_log`；生产环境需要更谨慎的版本化迁移，这里只为本地演示可重复。</p>
 */
@Component
@Order(0)
public class DataBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataBootstrap.class);

    private record Column(String name, String sqlType) {
    }

    // 表规格表：CSV 文件名 → H2 表名 → manifest.counts 里的键 → 列名/类型清单。
    // 顺序是加载顺序：先维度表（分类）再事实表；count 校验用同一份 SPECS，避免列/计数写两遍不同步。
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
            // 配置可以显式关闭导入（例如测试/只用已存在数据库的场景）。
            if (!properties.getBootstrap().isEnabled()) {
                log.info("Dataset bootstrap is disabled (videorec.bootstrap.enabled=false)");
                return;
            }
            Path dataDir = Paths.get(properties.getDataDir()).toAbsolutePath().normalize();
            Path manifestPath = dataDir.resolve("manifest.json");
            if (!Files.isRegularFile(manifestPath)) {
                // 没有数据也可启动：API 会返回空目录（健康检查 videos=0，推荐走兜底时为空）。
                // 这里 warn 而不是 fail-fast，是为了让“先起服务、稍后 prepare”的开发流程也能用；
                // README 的 quick start 则明确要求先 prepare 再启动。
                log.warn("No dataset manifest at {}. Run `python scripts/prepare_data.py` and restart; "
                        + "the API will serve an empty catalog until then.", manifestPath);
                return;
            }
            try {
                load(dataDir, manifestPath);
            } catch (RuntimeException e) {
                // 记住失败：latch 放行后，等待中的请求线程在 awaitReady() 里会看到 failure 并得到
                // 明确错误（而不是读半套数据）。最后仍要在 finally 里 markReady()，否则请求线程会
                // 卡满 300 秒。
                state.markFailed(e);
                throw e;
            }
        } finally {
            // 无论禁用/无 manifest/成功/失败，都要放行 latch：disabled 或跳过的情况不能让请求一直等。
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
        // schemaVersion 是程序↔数据生成器的兼容契约；生成器升级格式时这里必须同步，否则明确拒绝。
        if (schemaVersion != 1) {
            throw new IllegalStateException("Unsupported dataset manifest schemaVersion " + schemaVersion
                    + " at " + manifestPath + " (this application understands version 1)");
        }
        long referenceEpoch = manifest.path("referenceEpochSeconds").asLong(0);
        if (referenceEpoch <= 0) {
            throw new IllegalStateException("Manifest " + manifestPath + " has no positive referenceEpochSeconds");
        }
        JsonNode counts = manifest.path("counts");
        // expected 是从 manifest 读出的期望行数，后面既用于“已加载?”判断，也用于加载后校验。
        Map<String, Long> expected = new LinkedHashMap<>();
        for (TableSpec spec : SPECS) {
            expected.put(spec.table(), counts.path(spec.countKey()).asLong(-1));
        }
        for (TableSpec spec : SPECS) {
            Path csv = dataDir.resolve(spec.file());
            // 先检查所有 CSV 都在，再开始 DELETE/INSERT，避免删了一半才发现缺文件。
            if (!Files.isRegularFile(csv)) {
                throw new IllegalStateException("Dataset CSV missing: " + csv
                        + ". Run `python scripts/prepare_data.py` to regenerate .local/ then restart.");
            }
        }

        long existingVideos = count("video");
        String storedRef = storedReferenceEpoch();
        if (existingVideos > 0 && storedRef != null) {
            if (!storedRef.equals(Long.toString(referenceEpoch))) {
                // 时间轴变了：7 天已看/14 天新片窗口/新鲜度都以 referenceEpoch 为“现在”，混用会得到
                // 莫名其妙的结果，所以要求用户显式删 db 目录重来。
                throw new IllegalStateException("The H2 database at " + dataDir
                        + " was loaded for referenceEpochSeconds=" + storedRef + " but the manifest now says "
                        + referenceEpoch + ". Delete the `db` directory under " + dataDir
                        + " (or point videorec.data-dir elsewhere) and restart to reload the new dataset.");
            }
            if (isFullyLoaded(expected)) {
                // 幂等快路径：第二次启动（重启应用）只要数据集没变，就无需再花十几秒导入。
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
                // 逐表导入并记录耗时，方便定位 100 万行里哪张表最慢（实测 user_action 约 12.9 秒）。
                long tableStart = System.nanoTime();
                long inserted = loadTable(dataDir.resolve(spec.file()), spec);
                log.info("  loaded {} rows into {} in {} ms", inserted, spec.table(),
                        Math.round((System.nanoTime() - tableStart) / 1_000_000.0));
            }
            for (TableSpec spec : SPECS) {
                long actual = count(spec.table());
                long wanted = expected.get(spec.table());
                // user_action 允许“实际 >= 期望”：因为接口上报会向同一张表继续 INSERT，重启时行数
                // 只会更多。若用 == 判断，用户上报过一条后“已加载”检查会一直失败并重装。其它表是
                // 纯种子表，必须精确相等。这是本方法最容易忽略的一个点。
                boolean ok = "user_action".equals(spec.table()) ? actual >= wanted : actual == wanted;
                if (wanted < 0 || !ok) {
                    throw new IllegalStateException("Post-load count mismatch for " + spec.table()
                            + ": expected " + wanted + " (or more for reported actions), found " + actual);
                }
            }
            Map<String, String> meta = new LinkedHashMap<>();
            // meta 表保存“这是哪份数据/哪个时间轴/什么时候装的”；MERGE ... KEY(k) 是 H2 的 upsert。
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
            // 任何一步失败：清空已插入的种子表（不留半套），再向上抛让启动失败/记 failure。
            // 注意 rec_log 不在 clearSeedTables 里（不删审计日志）；重装后旧 rec_log 引用可能对不上新数据。
            log.error("Dataset load failed; clearing partially loaded seed tables", e);
            clearSeedTables();
            throw e;
        }
    }

    private boolean isFullyLoaded(Map<String, Long> expected) {
        // 逐表比对期望行数（user_action 同样用 >=）。wanted<0 表示 manifest 没这个计数，跳过检查。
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
        // 拼 SQL：列名清单用于 INSERT 目标列；SELECT 里用 H2 CSVREAD 读文件并按目标类型 CAST。
        // H2 的 CSVREAD 在 columnNames=null 时会把首行当表头，并把列名转成大写（"USER_ID" 等），
        // 所以这里的列名必须 toUpperCase。CSV 路径用单引号字符串，反斜杠转 /、单引号翻倍。
        String columns = spec.columns().stream().map(Column::name).collect(Collectors.joining(", "));
        String select = spec.columns().stream()
                .map(c -> "CAST(\"" + c.name().toUpperCase(Locale.ROOT) + "\" AS " + c.sqlType() + ")")
                .collect(Collectors.joining(", "));
        String csvLiteral = csvPath.toString().replace('\\', '/').replace("'", "''");
        // 一次 INSERT ... SELECT：H2 端完成整表读取与类型转换；比每条记录来回 Java↔JDBC 快得多。
        String sql = "INSERT INTO " + spec.table() + " (" + columns + ") SELECT " + select
                + " FROM CSVREAD('" + csvLiteral + "', NULL, 'charset=UTF-8')";
        jdbc.execute(sql);
        return count(spec.table());
    }

    private long count(String table) {
        // 表名只来自本类常量 SPECS，不是外部输入，所以这里拼接表名安全。
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return value == null ? 0 : value;
    }

    private void clearSeedTables() {
        // 删除顺序：先事实/关联表再主表（本库没建外键，顺序只是为了可读/便于以后加约束）。
        // 这里不会删除 rec_log（审计日志）或 user_action 的在线行——user_action 整表删除，所以在
        // 部分重载时上报过的行为也会丢失，这是 MVP 的“重置”语义。
        List<String> tables = new ArrayList<>(List.of("hot_video", "item_similarity", "user_action", "video",
                "app_user", "category", "meta"));
        for (String table : tables) {
            jdbc.update("DELETE FROM " + table);
        }
    }
}
