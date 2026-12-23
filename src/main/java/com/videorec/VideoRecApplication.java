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

    /**
     * 启动入口。
     *
     * <p>中文学习提示：除了标准的 Spring Boot 启动，这里在 `addInitializers` 里注册了一个很早就执行的
     * 初始化器：H2 的 file 数据库会自动建 `.mv.db` 文件，但<b>不会创建父目录</b>；如果 `.local/db/`
     * 不存在，DataSource 初始化就会失败。所以在 DataSource 创建前根据 `spring.datasource.url` 建目录。
     * 只处理 `jdbc:h2:file:` 开头的 URL（测试里的内存库 `jdbc:h2:mem:` 不需要目录，直接 return）。
     * 这是“框架生命周期钩子”的典型用法：比 `@PostConstruct` 更早，早于连接池初始化。构造
     * {@link SpringApplication} 后调用 `run(args)`；配置由 `application.yml` + 命令行覆盖。</p>
     */
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(VideoRecApplication.class);
        // H2 creates the database file but not its parent directory; make sure the directory exists
        // before the DataSource is initialised (also lets a fresh checkout start with an empty catalog).
        app.addInitializers(context -> {
            String url = context.getEnvironment().getProperty("spring.datasource.url", "");
            if (!url.startsWith("jdbc:h2:file:")) {
                return; // in-memory databases (tests) do not need a directory
            }
            // 目录来自 videorec.data-dir；用绝对归一化路径建 <dataDir>/db，与 application.yml 的
            // `jdbc:h2:file:./${videorec.data-dir}/db/videorec` 约定一致（相对路径相对进程工作目录）。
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
