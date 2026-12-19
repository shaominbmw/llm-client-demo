package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.repository.PgVectorStore;
import java.util.ArrayList;
import java.util.List;

/**
 * 检索管道：召回 → 精排 → 取 topK。
 *
 * 这是两阶段检索的标准结构：
 *
 *   157 个 chunk
 *        ↓ ① 召回（快，粗）—— 向量 + 关键词，20ms
 *     20 条候选
 *        ↓ ② 精排（慢，准）—— cross-encoder 逐对打分，约 140ms/条
 *      5 条
 *        ↓
 *     给大模型
 *
 * 为什么不能一步到位用精排：
 *   精排要对每个候选跑一次前向计算，157 条要 21 秒，百万级根本不可能。
 *   所以必须先用便宜的方法把范围缩小。
 *
 * 为什么不能只召回不精排：
 *   向量检索会把"词汇重叠但答非所问"的段落排前面
 *   （实测：问 J1 轴范围，"安装支架"那段向量分 0.863 排第一）。
 *   精排能把它压到 0.0003。
 */
public final class RetrievalPipeline {

    /**
     * 一个候选的完整信息，便于调试和评测。
     *
     * @param recallRank  召回阶段的排名（1 起）
     * @param recallScore 召回阶段的分数（向量相似度；关键词召回时为 0）
     * @param rerankRank  精排后的排名（1 起；未启用精排时为 0）
     * @param rerankScore 精排分数（未启用时为 0）
     */
    public record Candidate(PgVectorStore.Hit hit, int recallRank, double recallScore,
                            int rerankRank, double rerankScore) {
    }

    /** 一次检索的完整结果，含分段耗时 */
    public record Outcome(List<Candidate> candidates, long recallMs, long rerankMs, int recallCount) {
        public long totalMs() {
            return recallMs + rerankMs;
        }
    }

    private final HybridSearcher recall;
    private final Reranker reranker;   // 可为 null，表示不精排
    private final int recallN;
    private final int topK;

    public RetrievalPipeline(HybridSearcher recall, Reranker reranker, int recallN, int topK) {
        this.recall = recall;
        this.reranker = reranker;
        this.recallN = Math.max(topK, recallN);
        this.topK = topK;
    }

    public List<Candidate> retrieve(String question) throws Exception {
        return retrieveDetailed(question).candidates();
    }

    public Outcome retrieveDetailed(String question) throws Exception {
        // ① 召回
        long t0 = System.currentTimeMillis();
        List<HybridSearcher.Result> recalled = recall.search(question, recallN);
        long recallMs = System.currentTimeMillis() - t0;

        if (recalled.isEmpty()) {
            return new Outcome(List.of(), recallMs, 0, 0);
        }

        // ② 精排（可选）
        if (reranker == null) {
            List<Candidate> out = new ArrayList<>();
            int limit = Math.min(topK, recalled.size());
            for (int i = 0; i < limit; i++) {
                HybridSearcher.Result r = recalled.get(i);
                out.add(new Candidate(r.hit(), i + 1, r.similarity(), 0, 0));
            }
            return new Outcome(out, recallMs, 0, recalled.size());
        }

        long t1 = System.currentTimeMillis();
        List<String> texts = recalled.stream().map(r -> r.hit().content()).toList();
        List<Reranker.Score> scores = reranker.rerank(question, texts, topK);
        long rerankMs = System.currentTimeMillis() - t1;

        List<Candidate> out = new ArrayList<>();
        for (int i = 0; i < scores.size(); i++) {
            Reranker.Score s = scores.get(i);
            if (s.index() < 0 || s.index() >= recalled.size()) {
                continue;
            }
            HybridSearcher.Result r = recalled.get(s.index());
            out.add(new Candidate(r.hit(), s.index() + 1, r.similarity(), i + 1, s.score()));
        }
        return new Outcome(out, recallMs, rerankMs, recalled.size());
    }

    public String rerankerName() {
        return reranker == null ? "(未启用)" : reranker.modelName();
    }
}
