package com.wuxi.ai.rag;


import com.wuxi.ai.repository.PgVectorStore;
import com.wuxi.ai.service.RagService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 金标评测：读 doc/eval/golden-set-v1.json，跑一遍完整检索，输出可信指标。
 *
 * ── 为什么需要它 ──
 *   原来 RagEvalDemo 只有 10 题，单题就占 10 个百分点，
 *   90% 和 100% 之间可能只差一道题。「准确率 90%」这种话撑不住。
 *   本节扩到 46 题，覆盖 7 类问题，并单独统计拒答。
 *
 * ── 题型 ──
 *   retrieval : 单文档命中——前 K 条里出现「期望文档 + 任一标记」
 *   multi     : 跨文档——top-K 必须同时覆盖每个期望文档的标记
 *   refusal   : 应拒答——看精排最高分是否低于阈值（0.15）
 *
 * ── 三个必须避免的坑（都是前几节踩过的）──
 *   1. 标记必须真的存在于语料——写守卫子串/全角符号都会误杀正确答案
 *      （本题库曾出现 "40,000" vs "40，000" 的半角/全角差异）
 *   2. 必须校验文档来源——否则「控制柜 IP54」会被误判成「本体防护等级」的答案
 *   3. 每题允许多个可接受答案——「安装预留空间」在手册里有三处正确答案
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.GoldenEvalDemo
 * 只跑某一类：
 *   ... -Dexec.args="参数"
 */
public final class GoldenEvalDemo {

    private static final Path GOLDEN = Path.of("doc/eval/golden-set-v1.json");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 与 RagService 保持一致的配置 */
    private static final int RECALL_N = 10;
    private static final int TOP_K = 5;
    private static final double REFUSE_THRESHOLD = 0.15;

    private record Case(String id, String type, String category, String question,
                        String doc, List<String> markers,
                        Map<String, List<String>> markersByDoc) {
    }

    public static void main(String[] args) throws Exception {
        String filter = args.length > 0 ? args[0] : null;
        List<Case> cases = loadCases().stream()
                .filter(c -> filter == null || filter.equals(c.category()))
                .toList();

        if (cases.isEmpty()) {
            System.out.println("没有匹配的题目");
            return;
        }

        System.out.println("==== 金标评测 ====");
        System.out.println("题目来源: " + GOLDEN);
        System.out.println("题数: " + cases.size()
                + (filter == null ? "" : "（筛选: " + filter + "）"));
        System.out.printf("召回 %d 条 → 精排取 %d 条，拒答阈值 %.2f%n%n",
                RECALL_N, TOP_K, REFUSE_THRESHOLD);

        Embedder embedder = OpenAiCompatibleEmbedder.local();
        Reranker reranker = HttpReranker.local();

        try (PgVectorStore store = PgVectorStore.local()) {
            HybridSearcher recall = new HybridSearcher(store, embedder).weights(1.0, 0.0);
            RetrievalPipeline pipeline = new RetrievalPipeline(recall, reranker, RECALL_N, TOP_K);

            // 按题型分组统计
            // ⚠️ 跨文档题不能混进 Hit@K：
            //   multi 要求两个文档的标记都出现在前 K 条里，
            //   它不可能"#1 命中"（两个文档不能同时排第一）。
            //   混进去会把 Hit@1 整体拉低，这是统计口径错误，不是检索变差。
            List<Case> evalCases = cases.stream()
                    .filter(c -> "retrieval".equals(c.type())).toList();
            List<Case> multiCases = cases.stream()
                    .filter(c -> "multi".equals(c.type())).toList();
            List<Case> refusalCases = cases.stream()
                    .filter(c -> "refusal".equals(c.type())).toList();

            int hit1 = 0, hit3 = 0, hit5 = 0;
            double mrr = 0;
            Map<String, int[]> byCategory = new LinkedHashMap<>();   // category -> [hit1, hit3, hit5, total]
            List<String> misses = new ArrayList<>();
            long totalMs = 0;
            List<Map<String, Object>> details = new ArrayList<>();
            int multiCovered = 0;
            int refusalBlockedCount = 0;

            System.out.println("── 检索题（Hit@K / MRR）──");
            for (Case c : evalCases) {
                RetrievalPipeline.Outcome outcome = pipeline.retrieveDetailed(c.question());
                totalMs += outcome.totalMs();
                List<RetrievalPipeline.Candidate> cands = outcome.candidates();
                String[] contents = cands.stream().map(x -> x.hit().content()).toArray(String[]::new);
                String[] docs = cands.stream().map(x -> x.hit().docId()).toArray(String[]::new);

                int rank = findRank(contents, docs, c.doc(), c.markers());

                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("id", c.id());
                detail.put("category", c.category());
                detail.put("question", c.question());
                detail.put("rank", rank);
                details.add(detail);

                if (rank == 1) hit1++;
                if (rank >= 1 && rank <= 3) hit3++;
                if (rank >= 1) { hit5++; mrr += 1.0 / rank; }
                if (rank == 0) misses.add(c.id() + " " + c.question());

                int[] cat = byCategory.computeIfAbsent(c.category(), k -> new int[4]);
                cat[3]++;
                if (rank == 1) cat[0]++;
                if (rank >= 1 && rank <= 3) cat[1]++;
                if (rank >= 1) cat[2]++;

                String mark = rank == 0 ? "❌ 未命中" : "✔ #" + rank;
                if (rank == 0) {
                    System.out.printf("  %-9s %-16s %s%n", c.id(), c.category(), c.question());
                    System.out.printf("            %s%n", mark);
                } else if (rank > 1) {
                    System.out.printf("  %-9s %-16s %s  →  %s%n", c.id(), c.category(), c.question(), mark);
                }
            }

            int n = evalCases.size();
            System.out.println();
            System.out.println("── 汇总 ──");
            System.out.printf("  Hit@1 = %d/%d (%.1f%%)   Hit@3 = %d/%d (%.1f%%)   Hit@5 = %d/%d (%.1f%%)   MRR = %.3f%n",
                    hit1, n, hit1 * 100.0 / n,
                    hit3, n, hit3 * 100.0 / n,
                    hit5, n, hit5 * 100.0 / n,
                    n == 0 ? 0 : mrr / n);
            if (n > 0) {
                System.out.printf("  平均检索耗时: %.0f ms/题（召回+精排）%n", totalMs / (double) n);
            }

            System.out.println();
            System.out.println("── 分类别 ──");
            System.out.printf("  %-10s %6s %6s %6s %6s%n", "类别", "题数", "Hit@1", "Hit@3", "Hit@5");
            for (Map.Entry<String, int[]> e : byCategory.entrySet()) {
                int[] v = e.getValue();
                System.out.printf("  %-10s %6d %5.0f%% %5.0f%% %5.0f%%%n",
                        e.getKey(), v[3],
                        v[0] * 100.0 / v[3], v[1] * 100.0 / v[3], v[2] * 100.0 / v[3]);
            }

            if (!misses.isEmpty()) {
                System.out.println();
                System.out.println("未命中清单:");
                misses.forEach(m -> System.out.println("  - " + m));
            }

            // 跨文档题：单独统计覆盖率，不混进 Hit@K
            if (!multiCases.isEmpty()) {
                System.out.println();
                System.out.println("── 跨文档题（top-5 需覆盖所有期望文档）──");
                for (Case c : multiCases) {
                    RetrievalPipeline.Outcome o = pipeline.retrieveDetailed(c.question());
                    List<RetrievalPipeline.Candidate> cands = o.candidates();
                    String[] contents = cands.stream().map(x -> x.hit().content()).toArray(String[]::new);
                    String[] docs = cands.stream().map(x -> x.hit().docId()).toArray(String[]::new);
                    int worst = 1;
                    boolean anyMissing = false;
                    StringBuilder detail = new StringBuilder();
                    for (Map.Entry<String, List<String>> e : c.markersByDoc().entrySet()) {
                        int r = findRank(contents, docs, e.getKey(), e.getValue());
                        detail.append(e.getKey()).append("=").append(r == 0 ? "❌" : "#" + r).append(" ");
                        if (r == 0) {
                            anyMissing = true;   // 一旦缺一个文档，整体就不算覆盖
                        } else {
                            worst = Math.max(worst, r);
                        }
                    }
                    // 注意：不能写成 "worst = 0" 然后被后面的文档改回 1——
                    // 那会让"缺一个文档"被误报成覆盖（第一版就踩了这个坑）
                    boolean ok = !anyMissing;
                    if (ok) multiCovered++;
                    System.out.printf("  %-6s %-40s %s  %s%n",
                            c.id(), c.question(), ok ? "✅ 覆盖" : "❌ 未覆盖", detail.toString().trim());
                }
                System.out.printf("  覆盖率: %d/%d%n", multiCovered, multiCases.size());
            }

            // 拒答题
            if (!refusalCases.isEmpty()) {
                System.out.println();
                System.out.println("── 拒答题（应拒答）──");
                for (Case c : refusalCases) {
                    RetrievalPipeline.Outcome o = pipeline.retrieveDetailed(c.question());
                    double top = o.candidates().isEmpty() ? 0 : o.candidates().get(0).rerankScore();
                    boolean wouldRefuse = top < REFUSE_THRESHOLD;
                    if (wouldRefuse) refusalBlockedCount++;
                    System.out.printf("  %-6s %.4f  %s  %s%n",
                            c.id(), top, wouldRefuse ? "✅ 阈值拦下" : "⚠ 放给模型判断", c.question());
                }
                System.out.printf("  阈值拦截率: %d/%d (%.0f%%)；其余靠 prompt 约束兜底%n",
                        refusalBlockedCount, refusalCases.size(), refusalBlockedCount * 100.0 / refusalCases.size());
            }

            // 结构化输出，供回归对比用（4.3）
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("n", n);
            summary.put("hit1", n > 0 ? round(hit1 * 1.0 / n) : null);
            summary.put("hit3", n > 0 ? round(hit3 * 1.0 / n) : null);
            summary.put("hit5", n > 0 ? round(hit5 * 1.0 / n) : null);
            summary.put("mrr", n > 0 ? round(mrr / n) : null);
            summary.put("hit1Count", hit1 + "/" + n);
            summary.put("hit3Count", hit3 + "/" + n);
            summary.put("hit5Count", hit5 + "/" + n);
            summary.put("avgMs", n > 0 ? Math.round(totalMs * 1.0 / n) : null);
            summary.put("multiCovered", multiCovered + "/" + multiCases.size());
            summary.put("refusalBlocked", refusalBlockedCount + "/" + refusalCases.size());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("generatedAt", java.time.OffsetDateTime.now().toString());
            out.put("summary", summary);
            out.put("cases", details);
            JSON.writerWithDefaultPrettyPrinter()
                    .writeValue(Path.of("target/golden-eval.json").toFile(), out);
            System.out.println("  → 结构化结果写到 target/golden-eval.json");
        }
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /** 返回第一个「文档匹配 + 含任一标记」的排名（1 起），没有返回 0 */
    private static int findRank(String[] contents, String[] docs, String docPrefix, List<String> markers) {
        List<String> ms = markers.stream().map(String::toLowerCase).toList();
        for (int i = 0; i < contents.length; i++) {
            if (docs[i] == null || !docs[i].startsWith(docPrefix)) continue;
            String c = contents[i] == null ? "" : contents[i].toLowerCase();
            if (ms.stream().anyMatch(c::contains)) return i + 1;
        }
        return 0;
    }

    private static List<Case> loadCases() throws Exception {
        JsonNode root = JSON.readTree(GOLDEN.toFile());
        List<Case> out = new ArrayList<>();
        for (JsonNode n : root.path("cases")) {
            List<String> markers = new ArrayList<>();
            for (JsonNode m : n.path("markers")) markers.add(m.asText());
            Map<String, List<String>> byDoc = new LinkedHashMap<>();
            JsonNode mbd = n.path("markersByDoc");
            if (mbd.isObject()) {
                mbd.fields().forEachRemaining(e -> {
                    List<String> ms = new ArrayList<>();
                    for (JsonNode m : e.getValue()) ms.add(m.asText());
                    byDoc.put(e.getKey(), ms);
                });
            }
            out.add(new Case(
                    n.path("id").asText(),
                    n.path("type").asText("retrieval"),
                    n.path("category").asText("未分类"),
                    n.path("question").asText(),
                    n.path("doc").asText(null),
                    markers, byDoc));
        }
        return out;
    }

    private GoldenEvalDemo() {
    }
}
