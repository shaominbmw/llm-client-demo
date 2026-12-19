package com.wuxi.ai.controller;

import com.wuxi.ai.service.RagService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查。
 *
 * <pre>
 * GET /api/health
 * 返回 {"status":"ok","model":"local / qwen2.5-3b","chunks":465}
 * </pre>
 */
@RestController
public class HealthController {

    private final RagService ragService;

    public HealthController(RagService ragService) {
        this.ragService = ragService;
    }

    @GetMapping("/api/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "ok");
        m.put("model", ragService.llm().provider() + " / " + ragService.llm().defaultModel());
        m.put("chunks", ragService.chunkCount());
        return m;
    }
}
