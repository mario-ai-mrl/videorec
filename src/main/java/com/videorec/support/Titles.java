package com.videorec.support;

import java.util.Locale;

/** Shared title normalisation used by rerank dedupe and hot fallback dedupe. */
public final class Titles {

    private Titles() {
    }

    public static String normalize(String title) {
        if (title == null) {
            return "";
        }
        return title.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
