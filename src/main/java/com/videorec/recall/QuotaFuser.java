package com.videorec.recall;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Splits the candidate pool across recall channels by configured quota (largest-remainder method)
 * and fuses the per-channel candidate lists into one deduplicated list.
 *
 * <p>Quotas are filled channel by channel in quota-definition order. Each channel may contribute at
 * most its quota after sorting by score descending, then videoId ascending. A video recalled by
 * several channels appears once: it keeps the highest score (ties keep the earlier channel as the
 * primary one and its reason) and records every channel that contributed it.</p>
 *
 * <p><b>中文学习说明：</b>这个类干两件事：先把总候选池按权重“分蛋糕”，再按“每个通道最多拿自己那份”
 * 的规则把各路结果合成一个去重列表。为什么不用“每个通道各取前 N 条再简单拼接”？因为拼接会让
 * 排序强的通道主宰候选、弱通道没有位置，也会出现同一视频重复。配额给每一路保底曝光，融合再把
 * 重复视频合并为一条并记下它被哪些通道召回（用于解释）。注意“配额”限的是通道<b>提交的候选条数</b>，
 * 不是最终去重后的条数：后一个通道提交的重复视频也占它自己的名额。所以各通道 {@code selected}
 * 之和可能大于最终候选数，这是设计使然。</p>
 */
@Component
public class QuotaFuser {

    /** 融合后的候选：分数取各来源最高分；primaryChannel 是最高分来源（同分取配额顺序靠前者），channels 是全部来源。 */
    public record FusedCandidate(
            long videoId,
            double score,
            String primaryChannel,
            List<String> channels,
            String reason) {
    }

    /** 融合结果：候选列表 + 每个通道实际提交了多少条（含与他路重复的）。 */
    public record FuseResult(List<FusedCandidate> candidates, LinkedHashMap<String, Integer> selectedByChannel) {
    }

    /**
     * Allocates exactly {@code poolSize} slots across the channels in {@code weights} using the
     * largest-remainder method. Ties on the fractional remainder go to the earlier channel.
     *
     * <p>中文：最大余数法（Hamilton apportionment）。先按精确比例向下取整，剩下的名额按小数余数
     * 从大到小补 1；余数相同给配额表里靠前的通道。这样保证“配额之和恰好等于 poolSize”，不会因为
     * 逐一四舍五入多一个或少一个，并且 200×0.30/0.40/0.20/0.10 这类配置能精确得到 60/80/40/20。
     * {@code +1e-9} 是为了让 0.3×200 这类浮点结果的下取整不被 199.99999999 的误差吃掉。
     * {@code k % order.length} 是防御性写法：正常情况下 left < 通道数，循环不会绕圈。</p>
     */
    public LinkedHashMap<String, Integer> allocate(int poolSize, LinkedHashMap<String, Double> weights) {
        if (poolSize < 0) {
            throw new IllegalArgumentException("poolSize must be >= 0");
        }
        if (weights == null || weights.isEmpty()) {
            throw new IllegalArgumentException("quota weights must not be empty");
        }
        double total = 0.0;
        for (double weight : weights.values()) {
            if (!(weight > 0) || Double.isNaN(weight) || Double.isInfinite(weight)) {
                throw new IllegalArgumentException("quota weight must be a positive finite number: " + weight);
            }
            total += weight;
        }
        List<String> names = new ArrayList<>(weights.keySet());
        int[] base = new int[names.size()];
        double[] remainder = new double[names.size()];
        int allocated = 0;
        for (int i = 0; i < names.size(); i++) {
            double exact = poolSize * weights.get(names.get(i)) / total;
            double floor = Math.floor(exact + 1e-9);
            base[i] = (int) floor;
            remainder[i] = Math.max(0.0, exact - floor);
            allocated += base[i];
        }
        int left = poolSize - allocated;
        Integer[] order = new Integer[names.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.<Integer>comparingDouble(i -> -remainder[i]).thenComparingInt(i -> i));
        for (int k = 0; k < left; k++) {
            base[order[k % order.length]]++;
        }
        LinkedHashMap<String, Integer> result = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            result.put(names.get(i), base[i]);
        }
        return result;
    }

    /**
     * Applies the quotas and merges duplicate videos across channels.
     *
     * <p>中文：按 {@code quotas} 的迭代顺序（即配置的 hot→itemcf→tag→new）逐路取数。每一路先按
     * “分数降序、videoId 升序”稳定排序，再从头取满自己的配额。重复视频的合并规则：分数高者成为
     * 该视频的分数/主来源/解释文案，同分则保留先出现的通道（因此 {@code primaryChannel} 与配额
     * 顺序有关，不一定是“真正贡献最大”的通道）；{@code channels} 记录全部召回它的通道，按首次
     * 出现顺序。{@code selectedByChannel} 在去重之前累加，所以包含“提交了但与早先通道重复”的条目。
     * 这里不做过期/已看/下架过滤——那些在排序和重排阶段做。</p>
     */
    public FuseResult fuse(LinkedHashMap<String, Integer> quotas, Map<String, List<RecallChannel.Candidate>> candidatesByChannel) {
        if (quotas == null) {
            throw new IllegalArgumentException("quotas must not be null");
        }
        Map<Long, Mutable> merged = new LinkedHashMap<>();
        LinkedHashMap<String, Integer> selected = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> quotaEntry : quotas.entrySet()) {
            String channel = quotaEntry.getKey();
            int quota = Math.max(0, quotaEntry.getValue());
            selected.put(channel, 0);
            if (quota == 0) {
                continue;
            }
            List<RecallChannel.Candidate> raw = candidatesByChannel.get(channel);
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            List<RecallChannel.Candidate> sorted = new ArrayList<>(raw);
            sorted.sort(Comparator.<RecallChannel.Candidate>comparingDouble(c -> -c.score())
                    .thenComparingLong(RecallChannel.Candidate::videoId));
            int taken = 0;
            for (RecallChannel.Candidate candidate : sorted) {
                if (taken >= quota) {
                    break;
                }
                taken++;
                // 注意：先记 selected 再去重。配额是“这一路允许提交的名额”，不是“最终去重后的净增数”。
                selected.merge(channel, 1, Integer::sum);
                Mutable existing = merged.get(candidate.videoId());
                if (existing == null) {
                    Mutable fresh = new Mutable(candidate.videoId(), candidate.score(), channel,
                            Objects.requireNonNullElse(candidate.reason(), ""));
                    fresh.channels.add(channel);
                    merged.put(candidate.videoId(), fresh);
                } else {
                    if (!existing.channels.contains(channel)) {
                        existing.channels.add(channel);
                    }
                    if (candidate.score() > existing.score) {
                        // 只有严格大于才替换主来源：同分时保留先出现的通道，保证结果确定、可测。
                        existing.score = candidate.score();
                        existing.primaryChannel = channel;
                        existing.reason = Objects.requireNonNullElse(candidate.reason(), "");
                    }
                }
            }
        }
        List<FusedCandidate> result = new ArrayList<>(merged.size());
        for (Mutable m : merged.values()) {
            result.add(new FusedCandidate(m.videoId, m.score, m.primaryChannel, List.copyOf(m.channels), m.reason));
        }
        return new FuseResult(result, selected);
    }

    private static final class Mutable {
        // 为什么要有可变中间类：同一个 videoId 会被多路召回，需要一边遍历一边更新最高分与来源；
        // record 不可变，不方便做这种原地归并。最终仍转成不可变的 FusedCandidate 对外。
        private final long videoId;
        private double score;
        private String primaryChannel;
        private String reason;
        private final List<String> channels = new ArrayList<>();

        private Mutable(long videoId, double score, String primaryChannel, String reason) {
            this.videoId = videoId;
            this.score = score;
            this.primaryChannel = primaryChannel;
            this.reason = reason;
        }
    }
}
