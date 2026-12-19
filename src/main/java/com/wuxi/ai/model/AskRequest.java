package com.wuxi.ai.model;

/**
 * POST /api/ask 的请求体。
 *
 * @param question 用户问题
 * @param topK     取前几条资料（可不传，默认 5）
 */
public record AskRequest(String question, Integer topK) {
}
