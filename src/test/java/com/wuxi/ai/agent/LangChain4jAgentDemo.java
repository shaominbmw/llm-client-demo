package com.wuxi.ai.agent;


import com.wuxi.ai.mcp.SearchManualTool;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * 用 LangChain4j 实现同一个 Agent，和手写版对照。
 *
 * ── 对比设计 ──
 *   检索逻辑完全共用 `SearchManualTool`，只替换"Agent 那一层"的胶水代码。
 *   这样对比才公平：差别只在「谁来管循环、谁来解析工具调用」。
 *
 * ── 两种写法的代码量 ──
 *   手写版（AgentRunner）：约 300 行，自己处理循环、工具执行、护栏、收尾
 *   框架版（本类）：约 60 行，循环和工具调度都交给 AiServices
 *
 * ── 代价 ──
 *   框架版看不到中间步骤。手写版的 trace 能打印出
 *   "第 1 轮：调用 2 个工具 / → search_manual(...)"，框架版默认是黑盒，
 *   要看得挂 ChatModelListener，又是一层配置。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.LangChain4jAgentDemo
 */
public final class LangChain4jAgentDemo {

    private static final String QUESTION =
            "ER50-2700 机器人和 EC3-C 控制柜的防护等级分别是多少？";

    /** ── ① 工具：加个注解就行 ── */
    public static final class ManualTools {

        private final SearchManualTool delegate;

        public ManualTools(SearchManualTool delegate) {
            this.delegate = delegate;
        }

        @Tool("在埃夫特工业机器人的使用维护手册中检索资料。"
                + "涉及具体参数、型号规格、故障、操作步骤时必须调用。"
                + "可以多次调用；问两个型号时应分别检索。")
        public String searchManual(
                @P("检索词，尽量具体，例如 'EC3-C 控制柜 防护等级'") String query,
                @P("返回条数，默认 5") Integer topK) throws Exception {
            int k = topK == null ? 5 : topK;
            String args = "{\"query\":" + quote(query) + ",\"topK\":" + k + "}";
            String result = delegate.execute(args);

            // ── 关键：把工具的输出打出来 ──
            // 框架默认把这段 JSON 直接喂给模型，控制台看不到。
            // 手写版是靠 trace 打印的，这里手动补上，
            // 好让你分清"哪段是工具的、哪段是模型写的"。
            System.out.println("  ┌─【工具返回·SearchManualTool 产出·不是模型写的】");
            System.out.println("  │ 查询: " + query);
            System.out.println("  │ 原始JSON: " + abbreviate(result, 220));
            System.out.println("  └─────────────────────────────────────");

            return result;
        }

        private String abbreviate(String s, int n) {
            if (s == null) {
                return "";
            }
            String t = s.replaceAll("\\s+", " ");
            return t.length() <= n ? t : t.substring(0, n) + "…";
        }

        private String quote(String s) {
            return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
        }
    }

    /** ── ② Agent：就是一个接口 ── */
    public interface Assistant {
        @SystemMessage("""
                你是工业机器人设备维护助手。
                回答前必须调用 searchManual 工具查阅手册。
                问题涉及多个型号时，要分别检索。
                找不到就说"资料中未提及"，不要编造。
                回答末尾标注出处。""")
        String chat(@UserMessage String question);
    }

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("DEEPSEEK_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.out.println("缺少 DEEPSEEK_API_KEY");
            return;
        }

        System.out.println("==== LangChain4j 版 Agent ====");
        System.out.println("问题: " + QUESTION);
        System.out.println();

        // DeepSeek 是 OpenAI 兼容协议，LangChain4j 直接指过去即可
        OpenAiChatModel model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(apiKey)
                .modelName("deepseek-chat")
                .temperature(0.1)
                .maxTokens(1500)
                .build();

        try (SearchManualTool tool = new SearchManualTool()) {
            ManualTools manualTools = new ManualTools(tool);

            Assistant assistant = AiServices.builder(Assistant.class)
                    .chatModel(model)
                    .tools(manualTools)
                    .build();

            long t0 = System.currentTimeMillis();
            String answer = assistant.chat(QUESTION);
            long cost = System.currentTimeMillis() - t0;

            System.out.println("── 回答 ──");
            System.out.println(answer);
            System.out.println();
            System.out.printf("── 耗时: %.1f 秒 ──%n", cost / 1000.0);
            System.out.println();
            System.out.println("注意：整个过程看不到中间调了几次工具——");
            System.out.println("      要看得另挂 ChatModelListener，多一层配置。");
        }
    }

    private LangChain4jAgentDemo() {
    }
}
