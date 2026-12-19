package com.wuxi.ai.controller;

import com.wuxi.ai.model.AskRequest;
import com.wuxi.ai.model.AskResponse;
import com.wuxi.ai.service.RagService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalTime;

/**
 * 问答接口。
 *
 * <pre>
 * POST /api/ask   {"question":"...", "topK":5}
 * 返回 AskResponse（答案 + 引用来源 + 置信度 + 耗时）
 * </pre>
 */
@RestController
public class AskController {

    private final RagService ragService;

    public AskController(RagService ragService) {
        this.ragService = ragService;
    }

    @PostMapping("/api/ask")
    public AskResponse ask(@RequestBody AskRequest req) throws Exception {
        int topK = (req.topK() == null || req.topK() <= 0) ? 5 : req.topK();

        long t0 = System.currentTimeMillis();
        AskResponse resp = ragService.ask(req.question(), topK);
        long total = System.currentTimeMillis() - t0;

        System.out.printf("[%s] %s  →  %.1fs, %d 字, %d tokens%n",
                LocalTime.now().withNano(0), abbreviate(req.question()),
                total / 1000.0, resp.answer().length(), resp.tokens());
        return resp;
    }

    private static String abbreviate(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return t.length() <= 30 ? t : t.substring(0, 30) + "…";
    }
}
