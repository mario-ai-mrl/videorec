package com.videorec.dto;

/**
 * Response of {@code GET /api/v1/health}; counts come from the live H2 database / loaded catalog.
 *
 * <p>中文：轻量健康/就绪视图，同时也是数据集是否加载成功的自检：videos=目录视频数（3,883），
 * users/actions 是 H2 实时 COUNT（所以 actions 会随上报增加，不等于种子数量）、hotVideos/
 * similarityRows 是内存快照的规模；clockEpochSeconds/clockIso 是演示时钟（固定参考时刻）；
 * storage 由 spring.datasource.url 推导（h2-file 或 h2-mem）。它不走推荐链路、不写 rec_log，
 * 基准环境快照也调用它。注意这是简化的 health：不做 DB ping 超时/依赖探活。</p>
 */
public record HealthResponse(
        String status,
        String service,
        String version,
        long clockEpochSeconds,
        String clockIso,
        int videos,
        long users,
        long actions,
        int hotVideos,
        int similarityRows,
        String storage) {
}
