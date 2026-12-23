package com.videorec.recall;

import java.util.List;

/**
 * One recall path. Implementations return scored candidates sorted by score descending, with
 * scores normalised into [0, 1] (except the intentionally down-weighted new-content channel) so the
 * quota fuser can compare them. Channels do not apply per-user watched filtering - that is the
 * reranker's job - but they do skip offline, blacklisted and unknown videos.
 *
 * <p><b>中文学习说明：</b>这是“召回通道”的统一契约。新增一路召回只要实现本接口并注册为 Spring
 * bean，同时在 {@code videorec.recall.quota} 里加同名权重，就会自动被编排器调度（构造器会校验
 * bean 名与配额 key 是否一一对应）。写实现时请守住几条：1) 返回按分数降序的候选（虽然
 * {@link QuotaFuser} 会再排一次，但别依赖它兜底）；2) 分数归一到 [0,1]（new 通道故意只到 0.6），
 * 方便各路子融合；3) 不在这里做“已看过滤”——那是重排的职责，通道只跳过未知/下架；4) 实现是
 * Spring 单例、会被多个请求线程<b>并发调用</b>，所以不能有可变的实例状态，只读 {@link com.videorec.data.InMemoryStore}
 * 里不可变的启动快照；5) 别做重 IO/长循环——编排器给每路 20ms 预算，超时会被 cancel。</p>
 */
public interface RecallChannel {

    String name();

    List<Candidate> recall(RecallRequest request);

    /** 候选：videoId + 通道内归一分 [0,1] + 给用户看的解释文案（主来源的解释会成为最终 reason）。 */
    record Candidate(long videoId, double score, String reason) {
    }
}
