package com.wuxi.ai.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuxi.ai.llm.JsonExtractor;
import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmClientRegistry;
import com.wuxi.ai.llm.LlmConfig;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.LlmResponse;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.ResponseFormat;
import com.wuxi.ai.model.AskResponse;
import com.wuxi.ai.service.RagService;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 4.2 答案级评测：在 4.1 的「检索对不对」之外，补上「答案对不对」。
 *
 * ── 为什么需要它 ──
 *   Hit@K 只证明「材料找对了」，不能证明「模型读懂了、没编」。
 *   客户问的是「你答得准不准」，答案质量才是最终体验。
 *
 * ── 三个指标（RAGAS 的简化版）──
 *   faithfulness       答案的事实是否都能在检索到的资料里找到依据（有没有编）
 *   answer_relevance   答案有没有回答问题（答非所问没有）
 *   context_precision  检索回来的 5 条资料，有多少条真的有用
 *   （context_recall 需要标准参考答案，金标集只有标记，暂不实现——
 *     4.1 的 Hit@K 已经近似覆盖「该检索到的有没有检索到」）
 *
 * ── 怎么打的分 ──
 *   用一个 LLM 当裁判（同一个 DeepSeek），temperature=0，要求输出 JSON。
 *   同时再用规则查一下「答案里有没有出现该题的可接受标记」——零成本、可对照。
 *
 * ── 必须知道的局限 ──
 *   1. 自己做裁判有偏置（同一家模型、同一套知识）——分数只能横向对比「改之前/改之后」，
 *      不能当成绝对准确率。
 *   2. 金标集的题是照着我们的语料出的，不代表全部真实问题。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.AnswerEvalDemo
 */
public final class AnswerEvalDemo {

    private static final Path GOLDEN = Path.of("doc/eval/golden-set-v1.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TOP_K = 5;

    private static final String JUDGE_PROMPT = """
            你是一个严格的 RAG 评测裁判。给你【问题】【参考资料】【模型答案】，
            请输出 JSON 格式的评分（0.0 到 1.0）：

            1. faithfulness：答案的事实是否都能在参考资料中找到依据。
               1.0=完全有据；0.0=大量编造或参考资料里没有。
            2. answer_relevance：答案是否切题、直接回答了问题。
               1.0=完全切题；0.0=答非所问。
            3. context_precision：5 条参考资料中有多少条真正有助于回答这个问题。
               1.0=全部有用；0.0=全部无关。按比例给分（如 2/5 有用 → 0.4）。
            4. reason：一句话说明扣分原因。

            只输出这个 JSON，不要任何其他文字：
            {"faithfulness": 0.0, "answer_relevance": 0.0, "context_precision": 0.0, "reason": ""}
            """;

    private record Case(String id, String type, String category, String question,
                        String doc, List<String> markers,
                        Map<String, List<String>> markersByDoc) {
    }

    public static void main(String[] args) throws Exception {
        List<Case> cases = loadCases();
        if (args.length > 0 && !args[0].isBlank()) {
            List<String> ids = List.of(args[0].split(","));
            cases = cases.stream().filter(c -> ids.contains(c.id())).toList();
        }

        System.out.println("==== 4.2 答案级评测 ====");
        System.out.println("金标集: " + GOLDEN + "，共 " + cases.size() + " 题");
        System.out.println("裁判模型: DeepSeek（provider=deepseek, temperature=0）——生成可以是本地模型，裁判仍用云端");
        System.out.println();

        try (RagService service = new RagService()) {
            // ⚠️ 裁判必须显式用 deepseek provider，不能跟生成走默认 provider。
            //    4.6 用 LLM_DEFAULT=local 测本地模型时，第一版 judge=service.llm() 把裁判
            //    也换成了本地 3B（判得一塌糊涂，全 0）——本地生成必须配云端裁判才能对比。
            LlmClient judge = LlmClientRegistry.from(LlmConfig.load()).resolve("deepseek");

            int judged = 0;
            double sumFaith = 0, sumRel = 0, sumPrec = 0;
            int answerHits = 0, answerCases = 0;
            int refuseCases = 0, refuseCorrect = 0;
            int errorCount = 0;
            long totalTokens = 0;
            List<String> rows = new ArrayList<>();
            List<Map<String, Object>> details = new ArrayList<>();

            for (Case c : cases) {
                long t0 = System.currentTimeMillis();
                AskResponse resp;
                try {
                    resp = service.ask(c.question(), TOP_K);
                } catch (Exception e) {
                    System.out.printf("  %-8s ❌ 提问失败: %s%n", c.id(), e.getMessage());
                    errorCount++;
                    continue;
                }
                String context = service.lastContext();
                long elapsed = System.currentTimeMillis() - t0;

                boolean isRefusal = "refusal".equals(c.type());
                if (isRefusal) {
                    refuseCases++;
                    boolean ok = resp.refused() || !resp.answered();
                    if (ok) refuseCorrect++;
                    System.out.printf("  %-8s [拒答] %s  refused=%s answered=%s %s%n",
                            c.id(), c.question(), resp.refused(), resp.answered(),
                            ok ? "✅" : "❌ 应拒答却答了");
                    rows.add(c.id() + " | refusal | " + (ok ? "correct" : "wrong")
                            + " | refused=" + resp.refused() + " answered=" + resp.answered());
                    if (!ok) {
                        System.out.printf("           答案: %s%n",
                                resp.answer().replace("\n", " ").substring(0, Math.min(200, resp.answer().length())));
                    }
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("id", c.id());
                    d.put("type", "refusal");
                    d.put("question", c.question());
                    d.put("correct", ok);
                    d.put("refused", resp.refused());
                    d.put("answered", resp.answered());
                    d.put("topScore", resp.topScore());
                    d.put("confidence", resp.confidence());
                    d.put("answer", resp.answer());
                    d.put("tokens", resp.tokens());
                    details.add(d);
                    continue;
                }

                // 规则项：答案里有没有出现可接受标记
                answerCases++;
                boolean hit = answerContainsMarker(resp.answer(), c);
                if (hit) answerHits++;

                // LLM 裁判：只在有上下文时打分（被阈值拒答的没有上下文）
                JudgeResult jr = null;
                String judgeError = null;
                if (context != null && !context.isBlank() && resp.answered()) {
                    try {
                        jr = judge(judge, c.question(), context, resp.answer());
                        totalTokens += jr.tokens();
                        judged++;
                        sumFaith += jr.faithfulness;
                        sumRel += jr.relevance;
                        sumPrec += jr.precision;
                    } catch (Exception e) {
                        judgeError = e.getMessage();
                        errorCount++;
                    }
                }

                String line = String.format("  %-8s %-6s 标记=%s 忠实=%.2f 相关=%.2f 上下文精度=%.2f  %.0fs%s",
                        c.id(), c.category(), hit ? "✔" : "✘",
                        jr == null ? -1 : jr.faithfulness,
                        jr == null ? -1 : jr.relevance,
                        jr == null ? -1 : jr.precision,
                        elapsed / 1000.0,
                        judgeError == null ? "" : "  ⚠ " + judgeError);
                System.out.println(line);
                if (!hit || jr == null) {
                    System.out.printf("           答案: %s%n",
                            resp.answer().replace("\n", " ").substring(0, Math.min(160, resp.answer().length())));
                    if (jr != null && jr.reason() != null && !jr.reason().isBlank()) {
                        System.out.printf("           裁判理由: %s%n", jr.reason());
                    }
                }
                rows.add(c.id() + " | marker=" + hit + " | " + (jr == null ? "no-judge"
                        : String.format("faith=%.2f rel=%.2f prec=%.2f", jr.faithfulness, jr.relevance, jr.precision)));
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("id", c.id());
                d.put("type", c.type());
                d.put("category", c.category());
                d.put("question", c.question());
                d.put("markerHit", hit);
                d.put("refused", resp.refused());
                d.put("answered", resp.answered());
                d.put("topScore", resp.topScore());
                d.put("confidence", resp.confidence());
                d.put("answer", resp.answer());
                d.put("tokens", resp.tokens());
                d.put("elapsedMs", elapsed);
                d.put("context", context);
                if (jr != null) {
                    d.put("faithfulness", jr.faithfulness());
                    d.put("answerRelevance", jr.relevance());
                    d.put("contextPrecision", jr.precision());
                    d.put("judgeReason", jr.reason());
                }
                details.add(d);
            }

            System.out.println();
            System.out.println("==== 汇总 ====");
            if (judged > 0) {
                System.out.printf("  裁判打分 %d 题：忠实度 %.3f，答案相关性 %.3f，上下文精度 %.3f%n",
                        judged, sumFaith / judged, sumRel / judged, sumPrec / judged);
            }
            if (answerCases > 0) {
                System.out.printf("  规则项：答案含可接受标记 %d/%d (%.1f%%)%n",
                        answerHits, answerCases, answerHits * 100.0 / answerCases);
            }
            if (refuseCases > 0) {
                System.out.printf("  应拒答题正确拒答 %d/%d (%.1f%%)%n",
                        refuseCorrect, refuseCases, refuseCorrect * 100.0 / refuseCases);
            }
            System.out.printf("  失败/异常: %d 题%n", errorCount);
            System.out.printf("  裁判消耗 token: %d%n", totalTokens);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("cases", cases.size());
            summary.put("judged", judged);
            summary.put("faithfulness", judged > 0 ? round(sumFaith / judged) : null);
            summary.put("answerRelevance", judged > 0 ? round(sumRel / judged) : null);
            summary.put("contextPrecision", judged > 0 ? round(sumPrec / judged) : null);
            summary.put("markerHit", answerCases > 0 ? answerHits * 1.0 / answerCases : null);
            summary.put("markerHits", answerHits + "/" + answerCases);
            summary.put("refusalCorrect", refuseCases > 0 ? refuseCorrect * 1.0 / refuseCases : null);
            summary.put("refusalCorrectCount", refuseCorrect + "/" + refuseCases);
            summary.put("judgeTokens", totalTokens);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("summary", summary);
            out.put("cases", details);
            JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of("target/answer-eval-v1.json").toFile(), out);
            System.out.println("  → 详细结果写到 target/answer-eval-v1.json");
        }
    }

    private static boolean answerContainsMarker(String answer, Case c) {
        if (answer == null) return false;
        String a = answer.toLowerCase();
        if (c.markersByDoc() != null && !c.markersByDoc().isEmpty()) {
            for (Map.Entry<String, List<String>> e : c.markersByDoc().entrySet()) {
                boolean any = e.getValue().stream().anyMatch(m -> a.contains(m.toLowerCase()));
                if (!any) return false;
            }
            return true;
        }
        return c.markers().stream().anyMatch(m -> a.contains(m.toLowerCase()));
    }

    private record JudgeResult(double faithfulness, double relevance, double precision, String reason, int tokens) {
    }

    private static JudgeResult judge(LlmClient llm, String question, String context, String answer) throws Exception {
        String user = "【问题】\n" + question + "\n\n【参考资料】\n" + context + "\n\n【模型答案】\n" + answer;
        LlmRequest req = new LlmRequest("deepseek", "deepseek-chat",
                List.of(Msg.system(JUDGE_PROMPT), Msg.user(user)),
                0.0, 500, ResponseFormat.jsonObject());
        LlmResponse resp = llm.chat(req);
        String json = JsonExtractor.extract(resp.text());
        JsonNode n = JSON.readTree(json);
        return new JudgeResult(
                clamp(n.path("faithfulness").asDouble(0)),
                clamp(n.path("answer_relevance").asDouble(0)),
                clamp(n.path("context_precision").asDouble(0)),
                n.path("reason").asText(""),
                resp.totalTokens());
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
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
            out.add(new Case(n.path("id").asText(), n.path("type").asText("retrieval"),
                    n.path("category").asText("未分类"), n.path("question").asText(),
                    n.path("doc").asText(null), markers, byDoc));
        }
        return out;
    }

    private AnswerEvalDemo() {
    }
}
