package com.videorec.web;

import com.videorec.dto.ActionReportRequest;
import com.videorec.dto.ActionReportResponse;
import com.videorec.dto.ActionStateResponse;
import com.videorec.service.ActionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Behaviour entry points: {@code POST /api/v1/action/report} and
 * {@code GET /api/v1/action/state?userId=...}.
 *
 * <p><b>中文学习说明：</b>与 RecommendController 同样保持“薄控制器”。`@RequestBody(required=false)`
 * 让“完全没带 body”时控制器收到 null，再由 ActionService 抛 `BadRequestException("BAD_REQUEST",
 * "Request body is required")`——这样错误体与本项目其它 400 保持一致；如果保留默认的 required=true，
 * 空 body 会由 Spring 抛 HttpMessageNotReadableException，也被 handler 映射成 400 但 message 不同。
 * JSON 语法错误/格式不对时，Spring 在进入方法前就抛 HttpMessageNotReadableException → 400
 * “Request body is missing or is not valid JSON”。HTTP 层不负责事务/幂等，只在 Service 写库。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class ActionController {

    private final ActionService actionService;

    public ActionController(ActionService actionService) {
        this.actionService = actionService;
    }

    @PostMapping("/action/report")
    // @RequestBody 默认要求 Content-Type: application/json；不是 JSON 会被 handler 映射为 400。
    public ActionReportResponse report(@RequestBody(required = false) ActionReportRequest request) {
        return actionService.report(request);
    }

    /**
     * Restores a user's durable like/favorite/finish state after a page reload or user switch.
     * Missing/invalid userId is handled by Spring as 400; the service also rejects non-positive
     * values and unknown users.
     */
    @GetMapping("/action/state")
    public ActionStateResponse state(@RequestParam("userId") long userId) {
        return actionService.state(userId);
    }
}
