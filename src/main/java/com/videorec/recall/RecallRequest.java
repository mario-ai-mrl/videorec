package com.videorec.recall;

import java.util.List;

/**
 * Per-request input to the recall channels: identity, the fixed demo "now" and the user's recent
 * positive actions, ordered newest first (already limited by the history query).
 */
public record RecallRequest(long userId, long nowEpochSec, List<PositiveAction> positives) {

    public record PositiveAction(long videoId, int actionType, long createTime) {
    }
}
