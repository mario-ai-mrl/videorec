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
