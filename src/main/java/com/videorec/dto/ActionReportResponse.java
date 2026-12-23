package com.videorec.dto;

/**
 * Acknowledgement returned after an action row was written to {@code user_action}.
 *
 * <p>中文：accepted 恒为 true（能返回就代表已落库）；actionId 是数据库自增主键，后续可用来定位这条
 * 记录；createTime 是演示时钟的 epoch 秒（不是系统时间）；requestId 原样回显（没有传则为 null，JSON
 * 中该字段被省略）。注意响应只代表“写入成功”，不表示推荐模型已实时更新（见 ActionService 说明）。</p>
 */
public record ActionReportResponse(
        long actionId,
        boolean accepted,
        long userId,
        long videoId,
        int actionType,
        String requestId,
        long createTime) {
}
