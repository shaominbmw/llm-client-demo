package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.repository.PgVectorStore;
import java.util.List;

/**
 * 对比演示：召回顺序 vs 精排顺序。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RagRerankDemo
 * 指定问题：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RagRerankDemo -Dexec.args="M12x25 螺钉用在什么地方"
 */
public final class RagRerankDemo {

    private static final String DEFAULT_Q = "M12x25 螺钉用在什么地方";

    public static void main(String[] args) throws Exception {
        String question = args.length > 0 ? String.join(" ", args) : DEFAULT_Q;

        Embedder embedder = OpenAiCompatibleEmbedder.local();
        Reranker reranker = HttpReranker.local();

        try (PgVectorStore store = PgVectorStore.local()) {
            store.ensureSchema(embedder.dimension());
            HybridSearcher recall = new HybridSearcher(store, embedder).weights(1.0, 0.0);
            RetrievalPipeline pipeline = new RetrievalPipeline(recall, reranker, 10, 10);

            System.out.println("问题: " + question);
            System.out.println();

            RetrievalPipeline.Outcome outcome = pipeline.retrieveDetailed(question);

            System.out.printf("召回 %d 条（%d ms），精排 %d ms%n%n",
                    outcome.recallCount(), outcome.recallMs(), outcome.rerankMs());

            System.out.printf("%-4s %-8s %-10s %-8s %-8s %s%n",
                    "最终", "精排分", "召回排名", "向量分", "字数", "章节");
            System.out.println("-".repeat(96));
            for (RetrievalPipeline.Candidate c : outcome.candidates()) {
                System.out.printf("#%-3d %-8.4f 召回#%-5d %-8.3f %-8d %s%n",
                        c.rerankRank(),
                        c.rerankScore(),
                        c.recallRank(),
                        c.recallScore(),
                        c.hit().content().length(),
                        shorten(c.hit().section(), 30));
            }
            System.out.println();
            System.out.println("提示：注意「召回排名」和「最终排名」的差异，");
            System.out.println("      以及精排给长 chunk（字数多、内容杂）的分数是否偏低。");
        }
    }

    private static String shorten(String s, int n) {
        if (s == null || s.isBlank()) {
            return "(无章节)";
        }
        String t = s.strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private RagRerankDemo() {
    }
}
