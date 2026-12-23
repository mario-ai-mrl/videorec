package com.videorec.domain;

import java.util.List;

/**
 * A playable video in the recommendation catalog. {@code status == 1} means online; a video with
 * {@code blacklisted != 0} must never be recommended (compliance / takedown).
 */
public record Video(
        long id,
        String title,
        long categoryId,
        String categoryName,
        List<String> tags,
        int durationSec,
        long authorId,
        String authorName,
        String coverUrl,
        long playCount,
        int status,
        int blacklisted,
        long publishTime) {

    public boolean available() {
        return status == 1 && blacklisted == 0;
    }
}
