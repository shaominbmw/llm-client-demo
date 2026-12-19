package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.repository.PgVectorStore;
import java.util.List;

/**
 * 探测：无关问题的精排分数分布，用来定拒答阈值。
 *
 * 为什么必须实测：
 *   拒答阈值拍脑袋定会很危险。
 *   定高了，正常问题被拒答（用户觉得系统坏了）；
 *   定低了，无关问题照样硬答（用户觉得系统在胡说）。
 *   只有看清楚"有关"和"无关"两堆分数的实际分布，才能找到中间那条线。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.RefusalProbe
 */
public final class RefusalProbe {

    /** 手册里确实有答案的问题 */
    private static final List<String> ON_TOPIC = List.of(
            "本体的防护等级是多少",
            "J1轴的最大动作范围是多少",
            "更换润滑脂的加注量",
            "控制柜安装需要预留多少空间"
    );

    /** 手册里完全没有的（通用知识 / 闲聊 / 别家产品） */
    private static final List<String> OFF_TOPIC = List.of(
            "今天天气怎么样",
            "红烧肉怎么做",
            "Java 的垃圾回收原理是什么",
            "埃夫特公司的股票代码是多少",
            "这台机器人多少钱一台",
            "库卡机器人的防护等级是多少"
    );

    public static void main(String[] args) throws Exception {
        Embedder embedder = OpenAiCompatibleEmbedder.local();
        Reranker reranker = HttpReranker.local();

        try (PgVectorStore store = PgVectorStore.local()) {
            HybridSearcher recall = new HybridSearcher(store, embedder).weights(1.0, 0.0);
            RetrievalPipeline pipeline = new RetrievalPipeline(recall, reranker, 10, 3);

            System.out.println("==== 拒答阈值探测 ====");
            System.out.println("语料: " + store.count() + " 个 chunk");
            System.out.println();

            System.out.println("【相关问题】精排最高分应当明显更高");
            System.out.println("-".repeat(78));
            for (String q : ON_TOPIC) {
                RetrievalPipeline.Outcome o = pipeline.retrieveDetailed(q);
                double top = o.candidates().isEmpty() ? 0 : o.candidates().get(0).rerankScore();
                String sec = o.candidates().isEmpty() ? "-" : o.candidates().get(0).hit().section();
                System.out.printf("  %.4f   %-26s  %s%n", top, q, shorten(sec, 26));
            }

            System.out.println();
            System.out.println("【无关问题】精排最高分应当明显更低");
            System.out.println("-".repeat(78));
            for (String q : OFF_TOPIC) {
                RetrievalPipeline.Outcome o = pipeline.retrieveDetailed(q);
                double top = o.candidates().isEmpty() ? 0 : o.candidates().get(0).rerankScore();
                String sec = o.candidates().isEmpty() ? "-" : o.candidates().get(0).hit().section();
                System.out.printf("  %.4f   %-26s  %s%n", top, q, shorten(sec, 26));
            }

            System.out.println();
            System.out.println("看两组的最高分有没有清晰的分界线，据此定阈值。");
        }
    }

    private static String shorten(String s, int n) {
        if (s == null || s.isBlank()) {
            return "(无章节)";
        }
        String t = s.strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private RefusalProbe() {
    }
}
