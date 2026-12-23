package com.videorec.web;

import com.videorec.dto.RecommendResponse;
import com.videorec.service.RecommendService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Recommendation entry point. {@code userId} is required; {@code scene} (default {@code home}),
 * {@code device} (default {@code web}) and {@code count} (default 20, max 50) are optional.
 *
 * <p><b>中文学习说明：</b>Controller 只做 HTTP 参数绑定，然后转调 {@link RecommendService}；所有
 * 业务规则（默认值、范围、白名单、日志）都在 Service 里，方便单元测试直接调 Service，也让错误处理
 * 统一走 {@code ApiExceptionHandler}。Spring MVC 的参数绑定规则：`@RequestParam("userId") long` 是
 * 必填，没传→`MissingServletRequestParameterException`→400 BAD_REQUEST；传了 `abc`→类型转换失败→
 * 400 BAD_REQUEST；`count` 用 `Integer` 可空，省略时传 null 给 Service，由 Service 套默认 20。
 * 返回 record 会被 Jackson 自动序列化（包括嵌套 record 与 List）。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class RecommendController {

    private final RecommendService recommendService;

    public RecommendController(RecommendService recommendService) {
        this.recommendService = recommendService;
    }

    @GetMapping("/recommend")
    public RecommendResponse recommend(@RequestParam("userId") long userId,
                                       @RequestParam(value = "scene", required = false) String scene,
                                       @RequestParam(value = "device", required = false) String device,
                                       @RequestParam(value = "count", required = false) Integer count) {
        return recommendService.recommend(userId, scene, device, count);
    }
}
