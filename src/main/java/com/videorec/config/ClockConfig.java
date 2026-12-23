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
 */
@Configuration
public class ClockConfig {

    private static final Logger log = LoggerFactory.getLogger(ClockConfig.class);

    @Bean
    public Clock demoClock(VideoRecProperties properties, ObjectMapper objectMapper) {
        String fixed = properties.getClock().getFixedInstant();
        if (StringUtils.hasText(fixed)) {
            try {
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
                    Instant instant = Instant.ofEpochSecond(epochSeconds);
                    log.info("Using demo clock from {}: {}", manifest.toAbsolutePath(), instant);
                    return Clock.fixed(instant, ZoneOffset.UTC);
                }
                log.warn("{} has no positive referenceEpochSeconds; falling back to the system clock", manifest);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read " + manifest.toAbsolutePath(), e);
            }
        }
        log.warn("No manifest at {}; using the system UTC clock. Run scripts/prepare_data.py for deterministic demo data.",
                manifest.toAbsolutePath());
        return Clock.systemUTC();
    }
}
