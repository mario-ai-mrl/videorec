package com.videorec.web;

import com.videorec.dto.RecLogListResponse;
import com.videorec.service.RecLogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Recommendation audit log read-side: {@code GET /api/v1/rec/logs?limit=20&userId=...}.
 *
 * <p><b>中文学习说明：</b>两个 query 参数都可选：不传 limit 默认 20；不传 userId 查所有用户。
 * 控制器不校验（交给 RecLogService：limit 1..100、userId 正数，否则 400 带 INVALID_LIMIT /
 * INVALID_USER_ID）；类型不对（如 limit=abc）由 Spring 抛 MethodArgumentTypeMismatchException → 400
 * BAD_REQUEST。返回 `{count, logs:[…]}`。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class RecLogController {

    private final RecLogService recLogService;

    public RecLogController(RecLogService recLogService) {
        this.recLogService = recLogService;
    }

    @GetMapping("/rec/logs")
    public RecLogListResponse logs(@RequestParam(value = "limit", required = false) Integer limit,
                                   @RequestParam(value = "userId", required = false) Long userId) {
        return recLogService.list(limit, userId);
    }
}
