package com.videorec.domain;

import java.util.Set;

/**
 * Behaviour action types understood by the MVP. Seeds use 1..5 (mapped from MovieLens ratings);
 * 6 = favourite and 7 = share are report-only actions.
 */
public final class ActionType {

    public static final int EXPOSE = 1;
    public static final int CLICK = 2;
    public static final int PLAY = 3;
    public static final int FINISH = 4;
    public static final int LIKE = 5;
    public static final int FAVORITE = 6;
    public static final int SHARE = 7;

    /** Actions that express positive preference and therefore feed ItemCF / tag profiles. */
    public static final Set<Integer> POSITIVE = Set.of(FINISH, LIKE, FAVORITE);

    private static final double[] WEIGHTS = {0.0, 0.1, 0.5, 1.0, 2.0, 3.0, 4.0, 3.0};

    private ActionType() {
    }

    public static boolean isValid(int actionType) {
        return actionType >= 1 && actionType <= 7;
    }

    public static boolean isPositive(int actionType) {
        return POSITIVE.contains(actionType);
    }

    /** Interaction strength used by ItemCF seed weights and tag preference accumulation. */
    public static double weight(int actionType) {
        return actionType >= 1 && actionType < WEIGHTS.length ? WEIGHTS[actionType] : 0.0;
    }
}
