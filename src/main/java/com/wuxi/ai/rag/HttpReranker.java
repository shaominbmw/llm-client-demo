package com.wuxi.ai.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuxi.ai.llm.LlmException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通过本地 HTTP 服务调用 bge-reranker-v2-m3。
 *
 * 服务端是 D:\AI学习\Tools\rerank_server.py（端口 8002）。
 *
 * 超时设置得比较宽（120 秒），因为 CPU 推理 20 对大约要 3 秒，
 * 机器负载高时会更慢；真实项目里应该按实测延迟调整。
 */
public final class HttpReranker implements Reranker {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final String baseUrl;
    private final String model;
    private final Duration timeout;

    public HttpReranker(String baseUrl, String model) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
        this.timeout = Duration.ofSeconds(120);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** 默认：本机 rerank_server.py；容器里用 RERANK_BASE_URL=http://rerank:8002 */
    public static HttpReranker local() {
        String v = System.getenv("RERANK_BASE_URL");
        return new HttpReranker(v == null || v.isBlank() ? "http://127.0.0.1:8002" : v, "bge-reranker-v2-m3");
    }

    @Override
    public List<Score> rerank(String query, List<String> documents, int topK) {
        if (query == null || query.isBlank()) {
            throw new LlmException(LlmException.Kind.BAD_REQUEST, "rerank", "问题为空", null);
        }
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        body.put("documents", documents);
        body.put("topK", Math.min(topK, documents.size()));

        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(baseUrl + "/rerank"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            throw new LlmException(LlmException.Kind.BAD_REQUEST, "rerank", "请求构造失败", e);
        }

        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw new LlmException(LlmException.Kind.BAD_REQUEST, "rerank",
                        "HTTP " + resp.statusCode() + " -> " + resp.body(), null);
            }
            return parse(resp.body());
        } catch (IOException e) {
            throw new LlmException(LlmException.Kind.TIMEOUT, "rerank",
                    "连不上重排服务（是否已启动？" + baseUrl + "）: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(LlmException.Kind.UNKNOWN, "rerank", "被中断", e);
        }
    }

    private List<Score> parse(String raw) {
        try {
            JsonNode root = JSON.readTree(raw);
            JsonNode results = root.path("results");
            List<Score> out = new ArrayList<>();
            for (JsonNode r : results) {
                out.add(new Score(r.path("index").asInt(), r.path("score").asDouble()));
            }
            return out;
        } catch (Exception e) {
            throw new LlmException(LlmException.Kind.UNKNOWN, "rerank",
                    "解析重排结果失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String modelName() {
        return model;
    }
}
