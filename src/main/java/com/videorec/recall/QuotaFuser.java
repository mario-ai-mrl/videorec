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
 */
@Component
public class QuotaFuser {

    public record FusedCandidate(
            long videoId,
            double score,
            String primaryChannel,
            List<String> channels,
            String reason) {
    }

    public record FuseResult(List<FusedCandidate> candidates, LinkedHashMap<String, Integer> selectedByChannel) {
    }

    /**
     * Allocates exactly {@code poolSize} slots across the channels in {@code weights} using the
     * largest-remainder method. Ties on the fractional remainder go to the earlier channel.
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

    /** Applies the quotas and merges duplicate videos across channels. */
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
