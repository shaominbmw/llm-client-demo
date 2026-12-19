package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.repository.PgVectorStore;
import java.util.List;

/**
 * 检索评测：量化对比「纯向量 / 混合 / 精排」各种组合。
 *
 * ── 评测设计上踩过的三个坑（都写在这里，避免重犯）──
 *
 *   坑 1：只用一个答案标记
 *     「控制柜安装要预留多少空间」在手册里有三处正确答案：
 *       2.2.2 背面/两侧/前面各 150mm
 *       3.3.6 四侧 150mm 以上
 *       3.3.7 前方 1.3m、上方 2m、两边 0.9m
 *     只认 "150mm"，会把 3.3.7 这样的正确答案误判为未命中。
 *     → 改成 markers 列表，命中任意一个即可。
 *
 *   坑 2：只校验内容，不校验文档来源
 *     「本体的防护等级」正确答案在 ER50 手册（IP65 手腕 / IP54 其它）。
 *     但控制柜手册里也有 "IP54"，会被误判为命中。
 *     → 每题必须指定期望文档，两者同时满足才算命中。
 *
 *   坑 3：指标下降不等于效果变差
 *     修复 Chunker 的跨节重叠后，指标从 80% 掉到 70%——
 *     原因是之前靠"重叠带过来的假命中"，修复后消失了。
 *     实际检索质量没变。必须人工看内容，不能只看数字。
 *
 * ── 指标 ──
 *   Hit@1 / Hit@3 / Hit@5 —— 前 K 名里有没有正确答案
 *   MRR（平均倒数排名）—— 综合反映排得靠不靠前
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RagEvalDemo
 */
public final class RagEvalDemo {

    /**
     * @param question  用户问题
     * @param docPrefix 期望命中的文档（chunk.doc_id 的前缀），避免跨文档误判
     * @param markers   可接受的答案标记，命中任意一个即可
     */
    private record Case(String question, String docPrefix, List<String> markers) {
    }

    private static Case c(String question, String docPrefix, String... markers) {
        return new Case(question, docPrefix, List.of(markers));
    }

    private static final String ER50 = "01-ER50";
    private static final String EC3 = "03-EC3";

    private static final List<Case> CASES = List.of(
            c("J1轴的最大动作范围是多少", ER50, "±180"),
            c("M12x25 螺钉用在什么地方", ER50, "M12x25"),
            c("机器人的重复定位精度是多少", ER50, "±0.05"),
            c("ER50-2700 本体重量是多少", ER50, "637"),
            c("控制柜安装需要预留多少空间", EC3, "150mm", "1.3m", "0.9m"),
            c("各轴减速机润滑脂加注量", ER50, "1750"),
            c("机器人有几个轴", ER50, "6 Axis"),
            c("本体的防护等级是多少", ER50, "IP65", "IP54"),
            c("手腕部分允许搬运多少重量", ER50, "50 kg"),
            c("控制柜的防护等级", EC3, "IP54", "IP65")
    );

    /** 最终给模型几条 */
    private static final int TOP_K = 5;
    /** 精排的候选池大小 */
    private static final int RECALL_N = 10;

    private record Cand(String docId, String content) {
    }

    public static void main(String[] args) throws Exception {
        Embedder embedder = OpenAiCompatibleEmbedder.local();
        Reranker reranker = HttpReranker.local();

        try (PgVectorStore store = PgVectorStore.local()) {
            store.ensureSchema(embedder.dimension());

            System.out.println("==== 检索评测 ====");
            System.out.println("语料: " + store.count() + " 个 chunk");
            System.out.println("问题数: " + CASES.size() + "，指标: Hit@1 / Hit@3 / Hit@5 / MRR");
            System.out.println("判定: 文档来源 + 答案标记 同时满足");
            System.out.println("召回池: " + RECALL_N + "，最终返回: " + TOP_K);
            System.out.println();

            runConfig(store, embedder, null, "① 纯向量（无精排）", 1.0, 0.0);
            runConfig(store, embedder, null, "② 混合（无精排）", 1.0, 1.0);
            runConfig(store, embedder, reranker, "③ 纯向量 + 精排", 1.0, 0.0);
            runConfig(store, embedder, reranker, "④ 混合 + 精排", 1.0, 1.0);
        }
    }

    private static void runConfig(PgVectorStore store, Embedder embedder, Reranker reranker,
                                  String name, double vw, double kw) throws Exception {
        System.out.println("─".repeat(78));
        System.out.println("配置: " + name
                + String.format("  (向量 %.1f, 关键词 %.1f, 精排 %s)", vw, kw,
                reranker == null ? "关" : "开"));
        System.out.println("─".repeat(78));

        HybridSearcher recall = new HybridSearcher(store, embedder).weights(vw, kw);
        RetrievalPipeline pipeline = new RetrievalPipeline(recall, reranker, RECALL_N, TOP_K);

        int hit1 = 0;
        int hit3 = 0;
        int hit5 = 0;
        double mrr = 0;
        long totalRecallMs = 0;
        long totalRerankMs = 0;

        for (Case cs : CASES) {
            RetrievalPipeline.Outcome outcome = pipeline.retrieveDetailed(cs.question());
            totalRecallMs += outcome.recallMs();
            totalRerankMs += outcome.rerankMs();

            List<Cand> cands = outcome.candidates().stream()
                    .map(cd -> new Cand(cd.hit().docId(), cd.hit().content()))
                    .toList();

            int rank = findRank(cands, cs);

            if (rank == 1) {
                hit1++;
            }
            if (rank >= 1 && rank <= 3) {
                hit3++;
            }
            if (rank >= 1) {
                hit5++;
                mrr += 1.0 / rank;
            }

            System.out.printf("  %-28s %-10s %s%n", cs.question(),
                    rank == 0 ? "❌ 未命中" : ("#" + rank),
                    rank == 1 ? "" : "");
        }

        int n = CASES.size();
        System.out.println();
        System.out.printf("  Hit@1 = %d/%d (%.0f%%)   Hit@3 = %d/%d (%.0f%%)   Hit@5 = %d/%d (%.0f%%)   MRR = %.3f%n",
                hit1, n, hit1 * 100.0 / n,
                hit3, n, hit3 * 100.0 / n,
                hit5, n, hit5 * 100.0 / n,
                mrr / n);
        System.out.printf("  平均耗时: 召回 %d ms / 精排 %d ms / 合计 %d ms%n",
                totalRecallMs / n, totalRerankMs / n, (totalRecallMs + totalRerankMs) / n);
        System.out.println();
    }

    /** 返回第一个「文档对 + 含任一标记」的排名（1 起），没有返回 0 */
    private static int findRank(List<Cand> cands, Case cs) {
        List<String> markers = cs.markers().stream().map(String::toLowerCase).toList();
        for (int i = 0; i < cands.size(); i++) {
            Cand c = cands.get(i);
            if (c.docId() == null || !c.docId().startsWith(cs.docPrefix())) {
                continue;
            }
            String content = c.content() == null ? "" : c.content().toLowerCase();
            if (markers.stream().anyMatch(content::contains)) {
                return i + 1;
            }
        }
        return 0;
    }

    private RagEvalDemo() {
    }
}
