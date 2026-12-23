package com.videorec;

import com.videorec.config.VideoRecProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

@SpringBootApplication
@EnableConfigurationProperties(VideoRecProperties.class)
public class VideoRecApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(VideoRecApplication.class);
        // H2 creates the database file but not its parent directory; make sure the directory exists
        // before the DataSource is initialised (also lets a fresh checkout start with an empty catalog).
        app.addInitializers(context -> {
            String url = context.getEnvironment().getProperty("spring.datasource.url", "");
            if (!url.startsWith("jdbc:h2:file:")) {
                return; // in-memory databases (tests) do not need a directory
            }
            String dataDir = context.getEnvironment().getProperty("videorec.data-dir", ".local");
            Path dbDir = Paths.get(dataDir).toAbsolutePath().normalize().resolve("db");
            try {
                Files.createDirectories(dbDir);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot create database directory " + dbDir, e);
            }
        });
        app.run(args);
    }
}
