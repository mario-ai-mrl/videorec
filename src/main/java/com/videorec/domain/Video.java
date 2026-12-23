package com.videorec.domain;

import java.util.List;

/**
 * A playable video in the recommendation catalog. {@code status == 1} means online; a video with
 * {@code blacklisted != 0} must never be recommended (compliance / takedown).
 *
 * <p><b>中文学习说明：</b>为什么用 Java `record`？视频是不可变值对象，record 自动生成构造器、
 * accessor、equals/hashCode/toString，省掉大量样板代码。`id` 是业务主键（与 CSV/数据库一致）；
 * `categoryName`/`authorName`/`tags` 是加载时反规范化的展示字段；`publishTime` 是 epoch 秒，供
 * 新鲜度与“新片”窗口使用。`available()` 是唯一的“能否推荐”判断：`status==1`（上架）且
 * `blacklisted==0`（未被下架/风控）。排序层、兜底层都调用它，保证黑名单永不出现。</p>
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
