package com.videorec.web;

import com.videorec.dto.ActionReportRequest;
import com.videorec.dto.ActionReportResponse;
import com.videorec.service.ActionService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Behaviour reporting entry point: {@code POST /api/v1/action/report}. */
@RestController
@RequestMapping("/api/v1")
public class ActionController {

    private final ActionService actionService;

    public ActionController(ActionService actionService) {
        this.actionService = actionService;
    }

    @PostMapping("/action/report")
    public ActionReportResponse report(@RequestBody(required = false) ActionReportRequest request) {
        return actionService.report(request);
    }
}
