package com.wuxi.ai.model;

import java.util.List;

/**
 * 一条引用来源。
 *
 * @param doc            文档名
 * @param section        章节
 * @param pages          页码，如 "12-15"
 * @param score          精排分数（判断"是否真的回答了问题"，0~1）
 * @param retrievalScore 召回阶段的向量相似度（判断"字面上像不像"）
 * @param snippet        原文片段
 * @param images         附图文件路径
 */
public record Source(
        String doc,
        String section,
        String pages,
        double score,
        double retrievalScore,
        String snippet,
        List<String> images
) {
}
