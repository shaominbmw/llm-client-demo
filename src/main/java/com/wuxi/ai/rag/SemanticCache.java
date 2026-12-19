package com.wuxi.ai.rag;

import com.wuxi.ai.model.AskResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 4.5 语义缓存：问过的问题（或语义几乎一样的）直接复用上次的答案，不再走检索+精排+模型。
 *
 * ── 为什么阈值要设到 0.99 ──
 *   实测 bge-m3 余弦相似度（2026-12-19）：
 *      完全相同的问题                         1.0000
 *      「机器人支持哪些安装方式」加个问号        0.9959
 *      「EC3-C 控制柜防护等级是多少」加问号      0.9959
 *      「ER50-2700 本体重量是多少」去掉"是多少"  0.9665   ← 同一个答案
 *      **「控制柜上方需要留多少空间」vs「两侧」  0.9504  ← ✗ 答案不同（0.95 时误命中过！）**
 *      「J1轴最大动作范围」vs「J2轴」           0.9137  ← 答案不同
 *      「大修周期」改写                        0.8892  ← 同一个答案（会被漏掉）
 *      「控制柜前面留多远」vs「两侧留多少空间」   0.8711  ← 答案不同
 *   第一版阈值取 0.95，回归时实测把「上方/两侧」串成了同题（答了 2m 而问的是两侧）。
 *   现在取 0.99：只命中标点/空白级别的微差，宁可漏掉改写问法也不能串题。
 *   代价：换个说法（0.89）不会命中——安全优先的取舍。
 *
 * ── 局限 ──
 *   在内存里（重启就没了）；单机单进程。生产通常放 Redis + 向量索引。
 *   没有 TTL（换语料/换 prompt 后必须清，否则会返回旧答案）。
 */
public final class SemanticCache {

    /** 一条缓存 */
    public record Entry(String question, float[] vector, AskResponse response) {
    }

    private final double threshold;
    private final int maxSize;
    private final LinkedHashMap<Long, Entry> entries = new LinkedHashMap<>();
    private long nextId = 1;

    public SemanticCache(double threshold, int maxSize) {
        this.threshold = threshold;
        this.maxSize = maxSize;
    }

    /** 找最相似的一条；相似度 >= 阈值才返回 */
    public synchronized Optional<Entry> find(float[] queryVector) {
        Entry best = null;
        double bestSim = -1;
        for (Entry e : entries.values()) {
            double s = cosine(queryVector, e.vector());
            if (s > bestSim) {
                bestSim = s;
                best = e;
            }
        }
        if (best != null && bestSim >= threshold) {
            return Optional.of(best);
        }
        return Optional.empty();
    }

    public synchronized void put(String question, float[] vector, AskResponse response) {
        // 同一问题不重复存（向量完全相同的）
        for (Entry e : entries.values()) {
            if (e.question().equals(question)) {
                return;
            }
        }
        entries.put(nextId++, new Entry(question, vector, response));
        // 超过容量就丢掉最早的（FIFO，不是 LRU——够用）
        while (entries.size() > maxSize) {
            Long oldest = entries.keySet().iterator().next();
            entries.remove(oldest);
        }
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized void clear() {
        entries.clear();
    }

    public double threshold() {
        return threshold;
    }

    /** 余弦相似度 */
    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
