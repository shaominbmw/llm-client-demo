package com.wuxi.ai.mcp;


import com.wuxi.ai.service.RagService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuxi.ai.llm.Tool;
import com.wuxi.ai.rag.Embedder;
import com.wuxi.ai.rag.HttpReranker;
import com.wuxi.ai.rag.HybridSearcher;
import com.wuxi.ai.rag.OpenAiCompatibleEmbedder;
import com.wuxi.ai.repository.PgVectorStore;
import com.wuxi.ai.rag.RetrievalPipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具：在设备维护手册里检索。
 *
 * ── 为什么把它做成工具，而不是固定流程 ──
 *   现在的 RAG 是「每次必检索一次」，但真实问题经常需要：
 *     「ER50 和 EC3-C 的防护等级分别是多少？」→ 要查两次
 *     「上次说的那个润滑脂型号，它的更换周期是多久？」→ 要先查型号，再查周期
 *   做成工具后，模型可以自己决定查几次、每次查什么。
 *
 * ── 返回值为什么是 JSON ──
 *   模型读结构化结果比读自然语言准：
 *     {"found":true,"results":[{"pages":"P16","section":"表格 P16","text":"..."}]}
 *   它可以直接引用 pages 字段说出处。
 *
 * ── 为什么低分时返回 found:false 而不是噪音 ──
 *   检索总会返回 top5，哪怕完全不相关。如果原样给模型，
 *   它会硬着头皮从噪音里编答案。
 *   这里用和 RagService 相同的 0.15 阈值做一次过滤，
 *   明确告诉模型「没找到」，它才会如实说不知道。
 */
public final class SearchManualTool implements Tool, AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 与 RagService 保持一致的拒答阈值 */
    private static final double MIN_SCORE = 0.15;

    private final PgVectorStore store;
    private final RetrievalPipeline pipeline;

    public SearchManualTool() throws Exception {
        Embedder embedder = OpenAiCompatibleEmbedder.local();
        this.store = PgVectorStore.local();
        HybridSearcher recall = new HybridSearcher(store, embedder).weights(1.0, 0.0);
        this.pipeline = new RetrievalPipeline(recall, HttpReranker.local(), 10, 5);
    }

    @Override
    public String name() {
        return "search_manual";
    }

    @Override
    public String description() {
        return "在埃夫特工业机器人的使用维护手册中检索资料。"
                + "凡是涉及具体参数、型号规格、故障代码、操作步骤、安全要求的问题，都应该调用它。"
                + "可以多次调用：如果第一次没找全，换一个更具体的查询词再查。"
                + "例如问两个型号的差异时，应该分别查两次。";
    }

    @Override
    public String parametersSchema() {
        return """
                {"type":"object","properties":{
                  "query":{"type":"string","description":"检索词，尽量具体。例如 'EC3-C 控制柜 防护等级'、'J1轴 限位螺钉 规格'"},
                  "topK":{"type":"integer","description":"返回条数，默认 5，最多 8"}
                },"required":["query"]}""";
    }

    @Override
    public String execute(String argumentsJson) throws Exception {
        JsonNode args = argumentsJson == null || argumentsJson.isBlank()
                ? JSON.createObjectNode()
                : JSON.readTree(argumentsJson);

        String query = args.path("query").asText("").strip();
        if (query.isEmpty()) {
            return error("query 不能为空");
        }
        int topK = Math.max(1, Math.min(8, args.path("topK").asInt(5)));

        RetrievalPipeline.Outcome outcome = pipeline.retrieveDetailed(query);
        List<RetrievalPipeline.Candidate> candidates = outcome.candidates();

        if (candidates.isEmpty()) {
            return result(query, false, 0, List.of(), outcome.totalMs());
        }

        double top = candidates.get(0).rerankScore();
        if (top < MIN_SCORE) {
            // 明确告诉模型"没找到"，避免它从噪音里编
            return result(query, false, top, List.of(), outcome.totalMs());
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (RetrievalPipeline.Candidate c : candidates) {
            if (items.size() >= topK) {
                break;
            }
            if (c.rerankScore() < MIN_SCORE) {
                continue;
            }
            PgVectorStore.Hit h = c.hit();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("doc", h.docId());
            item.put("pages", h.startPage() == h.endPage()
                    ? "P" + h.startPage() : "P" + h.startPage() + "-" + h.endPage());
            item.put("section", h.section() == null || h.section().isBlank() ? "(无章节)" : h.section());
            item.put("score", Math.round(c.rerankScore() * 1000) / 1000.0);
            item.put("text", h.content() == null ? "" : h.content().replaceAll("\\s+", " ").strip());
            items.add(item);
        }

        // ── 实体校验：分数高不等于"资料里有这个东西" ──
        //
        // 实测踩的坑：问「SK-9999 型号的防护等级」，语料里根本没有 SK-9999
        // （0 条），但有 10 条讲"防护等级"。reranker 因为"防护等级"这个语义
        // 打了 0.501 的高分，工具就报了 found:true。
        // 模型这次自己发现型号对不上，但那是运气，不是设计。
        //
        // 修法：把查询里的硬 token（型号/编号）抽出来，检查是否真的出现在检索结果里。
        // 一个都没出现 → 资料里没有这个实体。
        //
        // ⚠️ token 要筛：像 "IP"、"SK" 这种纯字母短词太泛，
        //    语料里到处都是 IP20/IP54，拿来校验必然误判为"存在"。
        //    只校验「含数字且长度 ≥3」的：SK-9999、M12x25、ER50、E0012。
        List<String> hardTokens = HybridSearcher.extractTokens(query).stream()
                .filter(t -> t.length() >= 3 && t.matches(".*\\d.*"))
                .toList();
        if (!hardTokens.isEmpty() && !items.isEmpty()) {
            String joined = String.join(" ", items.stream()
                    .map(m -> String.valueOf(m.get("text"))).toList()).toLowerCase();
            boolean entityFound = hardTokens.stream()
                    .anyMatch(t -> joined.contains(t.toLowerCase()));
            if (!entityFound) {
                return entityMissing(query, hardTokens, top);
            }
        }

        return result(query, true, top, items, outcome.totalMs());
    }

    /** 查询里的型号/编号在资料中完全不存在 */
    private String entityMissing(String query, List<String> tokens, double topScore) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("found", false);
        out.put("topScore", Math.round(topScore * 1000) / 1000.0);
        out.put("missingTokens", tokens);
        out.put("results", List.of());
        out.put("hint", "检索到的内容里完全没有出现「" + String.join("、", tokens)
                + "」这个型号/编号。虽然找到了讲相关主题的段落，但都不是这个型号的。"
                + "请如实告诉用户：资料中没有这个型号的信息，可以提示他确认型号是否写错。不要编造。");
        return JSON.writeValueAsString(out);
    }

    private String result(String query, boolean found, double topScore,
                          List<Map<String, Object>> items, long elapsedMs) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("found", found);
        out.put("topScore", Math.round(topScore * 1000) / 1000.0);
        out.put("elapsedMs", elapsedMs);
        out.put("results", items);
        if (!found) {
            out.put("hint", "知识库中没有找到与该查询相关的内容。请换一个查询词，"
                    + "或者如果确实没有，就如实告诉用户资料中没有。不要编造。");
        }
        return JSON.writeValueAsString(out);
    }

    private String error(String message) throws Exception {
        return JSON.writeValueAsString(Map.of("found", false, "error", message));
    }

    public int corpusSize() {
        try {
            return store.count();
        } catch (Exception e) {
            return 0;
        }
    }

    @Override
    public void close() throws Exception {
        store.close();
    }
}
