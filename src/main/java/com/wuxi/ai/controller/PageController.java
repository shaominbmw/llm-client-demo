package com.wuxi.ai.controller;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.nio.charset.StandardCharsets;

/**
 * 页面跳转：
 *   GET /        → static/index.html（Spring Boot 自动作为欢迎页）
 *   GET /chat    → static/llm-chat.html（纯本地模型聊天页）
 */
@Controller
public class PageController {

    @GetMapping({"/chat", "/chat.html"})
    public ResponseEntity<Resource> chat() {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .body(new ClassPathResource("static/llm-chat.html"));
    }
}
