package com.videorec.data;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Loads the in-memory read model at startup so the first real request does not pay its cost.
 *
 * <p><b>中文学习说明：</b>Spring 的 `@Order` 决定 ApplicationRunner 顺序：`DataBootstrap` 是 0（先把
 * CSV 灌进 H2），`CatalogWarmer` 是 10（再触发 {@link InMemoryStore#ensureLoaded()} 把目录/相似度/
 * 热榜读进内存）。所以启动日志里先看到数据导入、再看到“In-memory read model loaded”。为什么需要
 * 预热：`ensureLoaded()` 是懒加载，如果不预热，第一个真实推荐请求要额外等加载（约 300ms）；这里
 * 在启动阶段付掉这笔时间，基准的第一批请求就稳定。目录为空（还没 prepare）时只 warn，不抛错——
 * 与 DataBootstrap 的“无 manifest 仍可启动”一致。</p>
 */
@Component
@Order(10)
public class CatalogWarmer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CatalogWarmer.class);

    private final InMemoryStore store;

    public CatalogWarmer(InMemoryStore store) {
        this.store = store;
    }

    @Override
    public void run(ApplicationArguments args) {
        // isEmpty() → ensureLoaded()：触发加载并等 BootstrapState 放行；空则提示怎么生成数据。
        if (store.isEmpty()) {
            log.warn("Catalog is empty after startup. Run `python scripts/prepare_data.py` (or point "
                    + "videorec.data-dir at a generated dataset) and restart to serve recommendations.");
            return;
        }
        log.info("Catalog warm-up complete: {} videos, {} hot entries", store.allVideos().size(),
                store.hotEntries().size());
    }
}
