package com.videorec.recall;

import java.util.List;

/**
 * One recall path. Implementations return scored candidates sorted by score descending, with
 * scores normalised into [0, 1] (except the intentionally down-weighted new-content channel) so the
 * quota fuser can compare them. Channels do not apply per-user watched filtering - that is the
 * reranker's job - but they do skip offline, blacklisted and unknown videos.
 */
public interface RecallChannel {

    String name();

    List<Candidate> recall(RecallRequest request);

    record Candidate(long videoId, double score, String reason) {
    }
}
