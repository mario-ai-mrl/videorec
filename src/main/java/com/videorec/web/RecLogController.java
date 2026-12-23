package com.videorec.web;

import com.videorec.dto.RecLogListResponse;
import com.videorec.service.RecLogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Recommendation audit log read-side: {@code GET /api/v1/rec/logs?limit=20&userId=...}. */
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
