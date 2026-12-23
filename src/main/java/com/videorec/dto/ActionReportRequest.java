package com.videorec.dto;

/**
 * Body of {@code POST /api/v1/action/report}. {@code userId}, {@code videoId} and {@code actionType}
 * are required; the rest are optional. {@code requestId} attributes the action to a previously
 * recommended request. Action types: 1 expose, 2 click, 3 play, 4 finish, 5 like, 6 favourite,
 * 7 share.
 *
 * <p><b>中文学习说明：</b>用<b>包装类型</b>（Long/Integer）而不是基本类型，才能区分“没传字段”与
 * “传了 0”——比如 actionType 没传要报 400 INVALID_ACTION_TYPE，而不是悄悄变成 0；playDurationSec
 * 没传则默认 0。record 没有校验注解，所有校验都在 `ActionService.report` 里手写完成（顺序：必填/
 * 范围 → 白名单 → 用户/视频存在性），便于给出本项目统一的错误 code。JSON 里未知字段会被 Jackson
 * 默认忽略；字段名必须与此 record 一致（camelCase）。requestId 可选，用于把这条行为和之前某次
 * `/recommend` 响应关联起来（仅归因，不校验）。</p>
 */
public record ActionReportRequest(
        Long userId,
        Long videoId,
        Integer actionType,
        Integer rating,
        Integer playDurationSec,
        String scene,
        String device,
        String requestId) {
}
