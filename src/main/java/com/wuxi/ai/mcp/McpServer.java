package com.wuxi.ai.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wuxi.ai.agent.SearchManualTool;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * 一个最小的 MCP Server：把「设备手册检索」暴露成标准 MCP 工具。
 *
 * ── MCP 是什么 ──
 *   Model Context Protocol，Anthropic 2024 年开源的开放标准。
 *   解决的问题：每个 AI 应用 × 每个工具 = N×M 套对接代码。
 *   MCP 把它变成 N+M：工具方写一个 Server，所有客户端都能用。
 *   业界叫它「AI 工具的 USB-C」。
 *
 * ── 协议长什么样 ──
 *   JSON-RPC 2.0，stdio 传输，【一行一条 JSON】。
 *   三个核心方法：
 *     initialize  → 握手，交换版本和能力
 *     tools/list  → 有哪些工具
 *     tools/call  → 调用工具
 *   外加一些通知（notifications/initialized）不需要回应。
 *
 * ── 致命细节 ──
 *   stdio 模式下，stdout 被协议独占！
 *   任何日志、调试输出打到 stdout 都会让客户端解析失败。
 *   所有日志必须走 stderr。
 *
 * 启动（由客户端通过 stdio 拉起）：
 *   java -cp target/classes com.wuxi.ai.mcp.McpServer
 *
 * 手动测试：
 *   见 McpTestClient
 */
public final class McpServer {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 支持的协议版本，客户端会协商 */
    private static final String PROTOCOL_VERSION = "2024-11-05";

    private static final String SERVER_NAME = "efort-manual";
    private static final String SERVER_VERSION = "1.0.0";

    public static void main(String[] args) throws Exception {
        log("MCP Server 启动，等待 stdio 请求...");

        BufferedReader in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(
                new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);

        try (SearchManualTool tool = new SearchManualTool()) {
            log("知识库连接成功，共 " + tool.corpusSize() + " 个片段");

            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode req;
                try {
                    req = JSON.readTree(line);
                } catch (Exception e) {
                    writeError(out, null, -32700, "JSON 解析失败: " + e.getMessage());
                    continue;
                }

                String method = req.path("method").asText("");
                JsonNode id = req.get("id");

                // 通知没有 id，不需要回应
                if (id == null || id.isNull()) {
                    log("收到通知: " + method);
                    continue;
                }

                try {
                    switch (method) {
                        case "initialize" -> writeResult(out, id, handleInitialize());
                        case "tools/list" -> writeResult(out, id, handleToolsList());
                        case "tools/call" -> writeResult(out, id, handleToolsCall(req, tool));
                        case "ping" -> writeResult(out, id, JSON.createObjectNode());
                        default -> writeError(out, id, -32601, "不支持的方法: " + method);
                    }
                } catch (Exception e) {
                    log("处理 " + method + " 出错: " + e);
                    writeError(out, id, -32603, "内部错误: " + e.getMessage());
                }
            }
        }
        log("stdin 关闭，服务退出");
    }

    /** 握手：告诉客户端我是谁、支持什么 */
    private static ObjectNode handleInitialize() {
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);

        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.putObject("tools");        // 声明支持 tools 能力
        result.set("capabilities", capabilities);

        ObjectNode serverInfo = JSON.createObjectNode();
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", SERVER_VERSION);
        result.set("serverInfo", serverInfo);

        log("initialize → 协议版本 " + PROTOCOL_VERSION);
        return result;
    }

    /** 列出工具 */
    private static ObjectNode handleToolsList() {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode tools = result.putArray("tools");

        ObjectNode t = tools.addObject();
        t.put("name", "search_manual");
        t.put("description",
                "在埃夫特工业机器人的使用维护手册中检索资料。"
                        + "涉及具体参数、型号规格、故障代码、操作步骤、安全要求时调用。"
                        + "可以多次调用，问多个型号时分别检索。");

        ObjectNode schema = t.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description", "检索词，尽量具体，例如 'EC3-C 控制柜 防护等级'");

        ObjectNode topK = props.putObject("topK");
        topK.put("type", "integer");
        topK.put("description", "返回条数，默认 5，最多 8");

        schema.putArray("required").add("query");

        log("tools/list → 返回 1 个工具");
        return result;
    }

    /** 调用工具 */
    private static ObjectNode handleToolsCall(JsonNode req, SearchManualTool tool) throws Exception {
        JsonNode params = req.path("params");
        String name = params.path("name").asText("");
        JsonNode arguments = params.path("arguments");

        if (!"search_manual".equals(name)) {
            ObjectNode result = JSON.createObjectNode();
            ArrayNode content = result.putArray("content");
            ObjectNode text = content.addObject();
            text.put("type", "text");
            text.put("text", "未知工具: " + name);
            result.put("isError", true);
            return result;
        }

        String argsJson = arguments.isMissingNode() || arguments.isNull()
                ? "{}" : JSON.writeValueAsString(arguments);

        log("tools/call → search_manual(" + argsJson + ")");
        long t0 = System.currentTimeMillis();
        String output = tool.execute(argsJson);
        long cost = System.currentTimeMillis() - t0;
        log("  ← " + cost + " ms, " + output.length() + " 字符");

        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode text = content.addObject();
        text.put("type", "text");
        text.put("text", output);
        result.put("isError", false);
        return result;
    }

    // ── JSON-RPC 输出 ──

    private static void writeResult(PrintWriter out, JsonNode id, ObjectNode result) {
        ObjectNode resp = JSON.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", id);
        resp.set("result", result);
        emit(out, resp);
    }

    private static void writeError(PrintWriter out, JsonNode id, int code, String message) {
        ObjectNode resp = JSON.createObjectNode();
        resp.put("jsonrpc", "2.0");
        if (id == null) {
            resp.putNull("id");
        } else {
            resp.set("id", id);
        }
        ObjectNode error = resp.putObject("error");
        error.put("code", code);
        error.put("message", message);
        emit(out, resp);
    }

    /** 一行一条 JSON，立刻 flush —— stdio 协议不能缓冲 */
    private static void emit(PrintWriter out, ObjectNode node) {
        out.println(node.toString());
        out.flush();
    }

    /** 日志只能走 stderr，stdout 属于协议 */
    private static void log(String message) {
        System.err.println("[mcp] " + message);
        System.err.flush();
    }

    private McpServer() {
    }
}
