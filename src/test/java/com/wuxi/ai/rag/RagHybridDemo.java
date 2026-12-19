package com.wuxi.ai.rag;


import com.wuxi.ai.repository.PgVectorStore;
import java.util.List;

/**
 * 对比演示：纯向量检索 vs 混合检索（向量 + IDF 加权关键词 + RRF）。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RagHybridDemo
 * 指定问题：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RagHybridDemo -Dexec.args="M12x25 是什么螺钉"
 */
public final class RagHybridDemo {

    private static final String[] QUESTIONS = {
            "J1轴的最大动作范围是多少",
            "M12x25 是什么规格的螺钉",
            "ER50-2700 最大负载是多少",
            "更换润滑脂的周期是多久"
    };

    public static void main(String[] args) throws Exception {
        List<String> questions = args.length > 0 ? List.of(String.join(" ", args)) : List.of(QUESTIONS);

        Embedder embedder = OpenAiCompatibleEmbedder.local();

        try (PgVectorStore store = PgVectorStore.local()) {
            store.ensureSchema(embedder.dimension());
            HybridSearcher hybrid = new HybridSearcher(store, embedder);

            for (String q : questions) {
                System.out.println("=".repeat(80));
                System.out.println("问题: " + q);

                HybridSearcher.Outcome outcome = hybrid.searchDetailed(q, 5, 20);
                System.out.println("语料总数: " + outcome.corpusSize());
                if (outcome.tokens().isEmpty()) {
                    System.out.println("硬 token: 无（纯中文问句，只有向量路工作）");
                } else {
                    for (HybridSearcher.TokenInfo t : outcome.tokens()) {
                        System.out.printf("  token %-12s df=%-3d 权重=%.3f  %s%n",
                                t.token(), t.df(), t.weight(), t.reason());
                    }
                }
                System.out.println();

                // 纯向量对照
                float[] qv = embedder.embed(q);
                List<PgVectorStore.Hit> vecOnly = store.search(qv, 5);

                System.out.printf("%-4s %-36s %-36s%n", "", "【纯向量】", "【混合】");
                System.out.println("-".repeat(80));
                int rows = Math.max(vecOnly.size(), outcome.results().size());
                for (int i = 0; i < rows; i++) {
                    System.out.printf("#%-2d %-36s %-36s%n",
                            i + 1, formatVec(vecOnly, i), formatMixed(outcome.results(), i));
                }
                System.out.println();
            }
        }
    }

    private static String formatVec(List<PgVectorStore.Hit> hits, int i) {
        if (i >= hits.size()) {
            return "";
        }
        PgVectorStore.Hit h = hits.get(i);
        return String.format("%.3f %s", h.score(), shorten(h.section(), 14));
    }

    private static String formatMixed(List<HybridSearcher.Result> hits, int i) {
        if (i >= hits.size()) {
            return "";
        }
        HybridSearcher.Result r = hits.get(i);
        return String.format("%.4f %s [%s]", r.rrf(), shorten(r.hit().section(), 10), r.route());
    }

    private static String shorten(String s, int n) {
        if (s == null || s.isBlank()) {
            return "(无章节)";
        }
        String t = s.strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private RagHybridDemo() {
    }
}
