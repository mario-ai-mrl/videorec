package com.videorec.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Demo clock. The generated data has a fixed reference instant written to manifest.json; the
 * application derives "now" from it so that the 7-day watched window and 14-day new-content window
 * stay stable between the offline preparation and every later demo run. Override with
 * {@code videorec.clock.fixed-instant}, or without a manifest the system UTC clock is used.
 *
 * <p><b>中文学习说明：</b>为什么整个演示要用“假时钟”？数据里的“最近 7 天已看”“14 天新片”“30 天
 * 半衰期新鲜度”都相对一个“现在”；如果每次重启都取系统时间，几天后再演示，窗口会漂走，测试也
 * 无法断言。`prepare_data.py` 把参考时刻写进 `manifest.json` 的 `referenceEpochSeconds`，应用启动
 * 时优先用它构造 `Clock.fixed(...)`。优先级：`videorec.clock.fixed-instant`（显式覆盖，测试/演示
 * 固定）→ `manifest.referenceEpochSeconds` → `Clock.systemUTC()`（无 manifest 的纯空库启动）。
 * 用 `Clock` bean 注入业务代码而不是到处 `Instant.now()`，正是为了把“时间”变成可替换依赖（测试里
 * 可以换固定时钟；这里生产也是 fixed）。非法 fixed-instant 直接启动失败（fail loud），不会静默忽略。
 * 时区统一 UTC（数据里 epoch 秒本身就是绝对时间；ZoneOffset.UTC 只影响打印）。</p>
 */
@Configuration
public class ClockConfig {

    private static final Logger log = LoggerFactory.getLogger(ClockConfig.class);

    @Bean
    public Clock demoClock(VideoRecProperties properties, ObjectMapper objectMapper) {
        String fixed = properties.getClock().getFixedInstant();
        if (StringUtils.hasText(fixed)) {
            try {
                // 必须是 ISO-8601 instant（带 Z/偏移量），如 2026-12-23T12:00:00Z；不合规直接启动失败。
                Instant instant = Instant.parse(fixed.trim());
                log.info("Using fixed clock from videorec.clock.fixed-instant: {}", instant);
                return Clock.fixed(instant, ZoneOffset.UTC);
            } catch (RuntimeException e) {
                throw new IllegalStateException(
                        "videorec.clock.fixed-instant is not an ISO-8601 instant (e.g. 2026-12-23T12:00:00Z): " + fixed, e);
            }
        }
        Path manifest = Paths.get(properties.getDataDir()).resolve("manifest.json");
        if (Files.isRegularFile(manifest)) {
            try {
                JsonNode root = objectMapper.readTree(manifest.toFile());
                long epochSeconds = root.path("referenceEpochSeconds").asLong(0);
                if (epochSeconds > 0) {
                    // 正常演示路径：时钟锁定在数据集生成时的参考时刻，重启/多次运行结果一致。
                    Instant instant = Instant.ofEpochSecond(epochSeconds);
                    log.info("Using demo clock from {}: {}", manifest.toAbsolutePath(), instant);
                    return Clock.fixed(instant, ZoneOffset.UTC);
                }
                log.warn("{} has no positive referenceEpochSeconds; falling back to the system clock", manifest);
            } catch (IOException e) {
                // manifest 存在但读不了：不能当作“没有 manifest”去用系统时钟（那会让数据窗口错位），
                // 所以 fail fast。
                throw new IllegalStateException("Cannot read " + manifest.toAbsolutePath(), e);
            }
        }
        log.warn("No manifest at {}; using the system UTC clock. Run scripts/prepare_data.py for deterministic demo data.",
                manifest.toAbsolutePath());
        return Clock.systemUTC();
    }
}
