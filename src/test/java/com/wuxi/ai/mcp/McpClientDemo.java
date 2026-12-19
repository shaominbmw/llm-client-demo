package com.wuxi.ai.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * MCP 客户端：拉起 McpServer 子进程，用 stdio + JSON-RPC 完成一次完整会话。
 *
 * 为什么必须用子进程测：
 *   MCP 的 stdio 传输就是这样工作的——客户端 fork 一个进程，
 *   通过 stdin/stdout 交换 JSON 行。只有真的起进程，才验证得了协议对不对。
 *   直接调 Java 方法是测不到 stdio 层的问题的（比如日志污染 stdout）。
 *
 * 会话流程（和真实客户端一致）：
 *   1. initialize                → 协商版本和能力
 *   2. notifications/initialized → 通知（无响应）
 *   3. tools/list                → 拿工具清单
 *   4. tools/call                → 真正查一次手册
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.mcp.McpClientDemo
 */
public final class McpClientDemo {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        // 用当前 JVM 的 classpath，子进程才能找到 jackson 等依赖
        String classpath = System.getProperty("java.class.path");
        String javaBin = System.getProperty("java.home") + "\\bin\\java.exe";

        System.out.println("==== MCP 客户端测试 ====");
        System.out.println("拉起子进程: McpServer");
        System.out.println();

        ProcessBuilder pb = new ProcessBuilder(
                javaBin, "-Dfile.encoding=UTF-8",
                "-cp", classpath,
                "com.wuxi.ai.mcp.McpServer");
        pb.redirectErrorStream(false);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);   // 服务端日志直接显示
        Process proc = pb.start();

        try (PrintWriter toServer = new PrintWriter(
                new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8), true);
             BufferedReader fromServer = new BufferedReader(
                     new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {

            // ① initialize
            section("① initialize");
            send(toServer, 1, "initialize", """
                    {"protocolVersion":"2024-11-05",
                     "capabilities":{},
                     "clientInfo":{"name":"demo-client","version":"1.0"}}""");
            JsonNode init = readOne(fromServer, 1);
            System.out.println("  服务端: " + pretty(init.path("result")));

            // ② 通知（不需要响应，但协议要求发）
            section("② notifications/initialized");
            ObjectNode note = JSON.createObjectNode();
            note.put("jsonrpc", "2.0");
            note.put("method", "notifications/initialized");
            toServer.println(note.toString());
            System.out.println("  已发送（通知无需响应）");

            // ③ tools/list
            section("③ tools/list");
            send(toServer, 2, "tools/list", "{}");
            JsonNode list = readOne(fromServer, 2);
            JsonNode tools = list.path("result").path("tools");
            for (JsonNode t : tools) {
                System.out.println("  工具名: " + t.path("name").asText());
                System.out.println("  说明: " + t.path("description").asText());
                System.out.println("  参数: " + t.path("inputSchema").path("properties").toString());
            }

            // ④ tools/call
            section("④ tools/call（真正查手册）");
            send(toServer, 3, "tools/call", """
                    {"name":"search_manual",
                     "arguments":{"query":"EC3-C 控制柜 防护等级","topK":3}}""");
            JsonNode call = readOne(fromServer, 3);
            JsonNode content = call.path("result").path("content");
            System.out.println("  isError: " + call.path("result").path("isError").asBoolean());
            for (JsonNode c : content) {
                String text = c.path("text").asText();
                System.out.println("  返回: " + abbreviate(text, 400));
            }

            System.out.println();
            System.out.println("==== 协议全程走通 ====");
        } finally {
            proc.destroy();
        }
    }

    private static void send(PrintWriter out, int id, String method, String paramsJson) {
        ObjectNode req = JSON.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        try {
            req.set("params", JSON.readTree(paramsJson));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        out.println(req.toString());
        out.flush();
    }

    /** 读到指定 id 的响应为止（跳过通知等无 id 消息） */
    private static JsonNode readOne(BufferedReader in, int expectedId) throws Exception {
        while (true) {
            String line = in.readLine();
            if (line == null) {
                throw new IllegalStateException("服务端提前关闭了连接");
            }
            if (line.isBlank()) {
                continue;
            }
            JsonNode msg = JSON.readTree(line);
            if (msg.has("id") && msg.get("id").asInt() == expectedId) {
                return msg;
            }
        }
    }

    private static String pretty(JsonNode node) {
        return node.toString();
    }

    private static void section(String title) {
        System.out.println("─".repeat(70));
        System.out.println(title);
        System.out.println("─".repeat(70));
    }

    private static String abbreviate(String s, int n) {
        String t = s.replaceAll("\\s+", " ");
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private McpClientDemo() {
    }
}
