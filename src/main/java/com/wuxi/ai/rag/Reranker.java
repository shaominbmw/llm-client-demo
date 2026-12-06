package com.wuxi.ai.rag;

import java.util.List;

/**
 * 重排接口：给「问题 + 候选文档」逐对打分。
 *
 * 为什么需要它（和向量检索的本质区别）：
 *   向量检索（双塔）：问题和文档【分别】编码成向量，再比距离。
 *                     它只知道"两段文字像不像"，不知道"这段有没有回答问题"。
 *   重排（交叉编码器）：问题和文档【一起】喂给模型，输出相关性分数。
 *                     它能看到"问题问的是 J1 轴范围，这段讲的是安装支架"。
 *
 * 代价是慢：每对都要跑一次前向计算，无法预计算、无法建索引。
 * 所以只能用在"少量候选"上——先召回 20 条，再精排。
 */
public interface Reranker {

    /**
     * @param index 在输入 documents 列表中的下标
     * @param score 相关性分数，通常 0~1，越高越相关
     */
    record Score(int index, double score) {
    }

    /**
     * 对候选文档重新打分排序。
     *
     * @param query     用户问题
     * @param documents 候选文档原文
     * @param topK      返回前几条
     * @return 按分数从高到低排序的下标 + 分数
     */
    List<Score> rerank(String query, List<String> documents, int topK);

    String modelName();
}
