package com.wuxi.ai.model;

import java.util.List;

/**
 * 问答接口的响应。
 *
 * @param answer     模型生成的答案
 * @param sources    引用的资料
 * @param answered   是否真的基于资料回答了（false = 资料里没有）
 * @param refused    是否在调用模型【之前】就被拒答（低分预处理，省钱且更可靠）
 * @param confidence 置信度：high / medium / low，由精排最高分推导
 * @param topScore   精排最高分，前端可展示
 * @param warning    引用校验的告警（正常为 null）
 * @param reranked   本次是否走了精排（精排服务挂掉时会降级为纯召回）
 * @param embedMs    向量化耗时
 * @param searchMs   召回耗时
 * @param rerankMs   精排耗时
 * @param llmMs      模型生成耗时
 * @param tokens     消耗 token
 * @param cacheHit   本次是否命中语义缓存（命中时没走检索/精排/模型，耗时=向量化）
 * @param model      实际调用的模型名（4.5 分级路由后可能是 flash 或 pro）
 */
public record AskResponse(
        String answer,
        List<Source> sources,
        boolean answered,
        boolean refused,
        String confidence,
        double topScore,
        String warning,
        boolean reranked,
        long embedMs,
        long searchMs,
        long rerankMs,
        long llmMs,
        int tokens,
        boolean cacheHit,
        String model
) {
}
