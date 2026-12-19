package com.wuxi.ai.obs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuxi.ai.model.AskResponse;
import com.wuxi.ai.model.Source;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 把一次 RAG 问答上报到 Langfuse（自托管的 v2 实例）。
 *
 * ── 为什么不用 SDK ──
 *   Langfuse 官方只有 Python / TypeScript SDK，没有 Java 版。
 *   但它暴露了一个 **HTTP ingestion API**（POST /api/public/ingestion，Basic 认证），
 *   我们直接用 JDK 自带的 HttpClient + Jackson 调，**零新增依赖**。
 *
 * ── 上报结构（trace 是一棵树）──
 *   trace  rag.ask          一次问答
 *     ├─ span      embed     向量化      embedMs
 *     ├─ span      retrieval 召回        searchMs
 *     ├─ span      rerank    精排        rerankMs
 *     └─ generation llm      生成        llmMs + usage（promptTokens / completionTokens）
 *
 * ── 开关 ──
 *   环境变量 LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY 为空时返回 null（不埋点），
 *   这样没配 Langfuse 的机器完全不受影响。
 *   可选 LANGFUSE_HOST，默认 http://localhost:3000
 */
public final class LangfuseTracer {

    private final String host;
    private final String publicKey;
    private final String secretKey;
    // 必须用 HTTP/1.1：JDK HttpClient 默认会尝试 HTTP/2 升级（h2c），
    // 而 Langfuse（Next.js 服务）在明文 HTTP 下不认升级请求，会直接断连接，
    // 报 "HTTP/1.1 header parser received no bytes"。
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final ObjectMapper json = new ObjectMapper();

    private LangfuseTracer(String host, String publicKey, String secretKey) {
        this.host = host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        this.publicKey = publicKey;
        this.secretKey = secretKey;
    }

    /** 没配 key 就返回 null——调用方判空即可，不影响主流程 */
    public static LangfuseTracer fromEnv() {
        String host = env("LANGFUSE_HOST", "http://localhost:3000");
        String pk = env("LANGFUSE_PUBLIC_KEY", "");
        String sk = env("LANGFUSE_SECRET_KEY", "");
        if (pk.isBlank() || sk.isBlank()) {
            return null;
        }
        return new LangfuseTracer(host, pk, sk);
    }

    /**
     * 上报一次问答。不抛异常——观测失败绝不能拖垮业务。
     *
     * @param model           实际调用的模型名（如 deepseek-chat）
     * @param promptTokens    LLM 输入 token
     * @param completionTokens LLM 输出 token
     * @param context         喂给模型的【参考资料】原文
     */
    public void traceRag(String question, AskResponse resp, String model,
                         int promptTokens, int completionTokens, String context) {
        try {
            // 用「结束时间往回推」拼出各阶段的起止时间——AskResponse 里只有耗时没有绝对时间
            Instant end = Instant.now();
            Instant llmStart = end.minusMillis(Math.max(0, resp.llmMs()));
            Instant rerankEnd = llmStart;
            Instant rerankStart = rerankEnd.minusMillis(Math.max(0, resp.rerankMs()));
            Instant searchEnd = rerankStart;
            Instant searchStart = searchEnd.minusMillis(Math.max(0, resp.searchMs()));
            Instant embedEnd = searchStart;
            Instant embedStart = embedEnd.minusMillis(Math.max(0, resp.embedMs()));

            String traceId = UUID.randomUUID().toString();

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("topScore", resp.topScore());
            meta.put("confidence", resp.confidence());
            meta.put("refused", resp.refused());
            meta.put("answered", resp.answered());
            meta.put("reranked", resp.reranked());
            meta.put("tokens", resp.tokens());
            meta.put("cacheHit", resp.cacheHit());
            if (resp.warning() != null) {
                meta.put("warning", resp.warning());
            }
            List<Map<String, Object>> srcList = new ArrayList<>();
            if (resp.sources() != null) {
                for (Source s : resp.sources()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("doc", s.doc());
                    m.put("section", s.section());
                    m.put("pages", s.pages());
                    m.put("score", s.score());
                    srcList.add(m);
                }
            }
            meta.put("sources", srcList);

            List<Map<String, Object>> batch = new ArrayList<>();

            Map<String, Object> traceBody = new LinkedHashMap<>();
            traceBody.put("id", traceId);
            traceBody.put("name", "rag.ask");
            traceBody.put("timestamp", embedStart.toString());
            traceBody.put("input", question);
            traceBody.put("output", resp.answer());
            traceBody.put("metadata", meta);
            traceBody.put("tags", List.of("rag"));
            batch.add(event("trace-create", traceBody));

            if (resp.embedMs() > 0) {
                batch.add(span(traceId, "embed", embedStart, embedEnd, Map.of("model", "bge-m3")));
            }
            if (resp.searchMs() > 0) {
                batch.add(span(traceId, "retrieval", searchStart, searchEnd, Map.of()));
            }
            if (resp.rerankMs() > 0) {
                batch.add(span(traceId, "rerank", rerankStart, rerankEnd, Map.of("model", "bge-reranker-v2-m3")));
            }

            if (resp.llmMs() > 0) {
                Map<String, Object> genBody = new LinkedHashMap<>();
                genBody.put("id", UUID.randomUUID().toString());
                genBody.put("traceId", traceId);
                genBody.put("name", "llm.answer");
                genBody.put("startTime", llmStart.toString());
                genBody.put("endTime", end.toString());
                genBody.put("model", model == null ? "unknown" : model);
                Map<String, Object> in = new LinkedHashMap<>();
                in.put("question", question);
                in.put("context", context == null ? "" : context);
                genBody.put("input", in);
                genBody.put("output", resp.answer());
                Map<String, Object> usage = new LinkedHashMap<>();
                usage.put("input", promptTokens);
                usage.put("output", completionTokens);
                usage.put("total", promptTokens + completionTokens);
                usage.put("unit", "TOKENS");
                genBody.put("usage", usage);
                batch.add(event("generation-create", genBody));
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("batch", batch);
            post(json.writeValueAsString(payload));
        } catch (Exception e) {
            // 观测失败不影响业务
            System.err.println("[langfuse] trace failed: " + e.getMessage());
        }
    }

    private Map<String, Object> span(String traceId, String name, Instant start, Instant end,
                                     Map<String, Object> meta) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", UUID.randomUUID().toString());
        b.put("traceId", traceId);
        b.put("name", name);
        b.put("startTime", start.toString());
        b.put("endTime", end.toString());
        if (meta != null && !meta.isEmpty()) {
            b.put("metadata", meta);
        }
        return event("span-create", b);
    }

    private Map<String, Object> event(String type, Map<String, Object> body) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", UUID.randomUUID().toString());
        e.put("timestamp", Instant.now().toString());
        e.put("type", type);
        e.put("body", body);
        return e;
    }

    private void post(String body) throws Exception {
        String auth = Base64.getEncoder()
                .encodeToString((publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(URI.create(host + "/api/public/ingestion"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() >= 300) {
            System.err.println("[langfuse] ingestion failed: HTTP " + res.statusCode() + " " + res.body());
        }
    }

    private static String env(String name, String defaultValue) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? defaultValue : v;
    }
}
