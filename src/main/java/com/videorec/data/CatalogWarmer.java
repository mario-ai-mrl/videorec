package com.videorec.data;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Loads the in-memory read model at startup so the first real request does not pay its cost. */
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
        if (store.isEmpty()) {
            log.warn("Catalog is empty after startup. Run `python scripts/prepare_data.py` (or point "
                    + "videorec.data-dir at a generated dataset) and restart to serve recommendations.");
            return;
        }
        log.info("Catalog warm-up complete: {} videos, {} hot entries", store.allVideos().size(),
                store.hotEntries().size());
    }
}
