package com.wuxi.ai.agent;


import com.wuxi.ai.mcp.SearchManualTool;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * 对照实验：同一个问题，给不给工具，差别有多大。
 *
 * 这个实验回答一个根本问题：
 *   「SearchManualTool 到底有什么用？不用它行不行？」
 *
 * 结论会是：不用它，模型只能靠训练时的通用知识猜——
 * 而埃夫特 ER50-2700 这种具体型号的参数，它不可能知道。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.NoToolDemo
 */
public final class NoToolDemo {

    private static final String QUESTION = "ER50-2700 机器人的防护等级是多少？";

    /** 没有工具可用的助手 */
    public interface PlainAssistant {
        @SystemMessage("你是工业机器人设备维护助手。回答要准确、简洁。")
        String chat(@UserMessage String question);
    }

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("DEEPSEEK_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.out.println("缺少 DEEPSEEK_API_KEY");
            return;
        }

        OpenAiChatModel model = OpenAiChatModel.builder()
                .baseUrl("https://api.deepseek.com/v1")
                .apiKey(apiKey)
                .modelName("deepseek-chat")
                .temperature(0.1)
                .maxTokens(600)
                .build();

        System.out.println("==== 对照实验：没有工具会怎样 ====");
        System.out.println("问题: " + QUESTION);
        System.out.println();

        // ① 不给工具：模型只能靠自己
        System.out.println("─".repeat(78));
        System.out.println("① 不给工具（纯模型）");
        System.out.println("─".repeat(78));

        PlainAssistant plain = AiServices.builder(PlainAssistant.class)
                .chatModel(model)
                .build();          // 没有 .tools(...)

        long t0 = System.currentTimeMillis();
        String blind = plain.chat(QUESTION);
        long t1 = System.currentTimeMillis();

        System.out.println(blind);
        System.out.printf("%n耗时: %.1f 秒%n", (t1 - t0) / 1000.0);
        System.out.println();

        // ② 给工具：模型能查手册
        System.out.println("─".repeat(78));
        System.out.println("② 给工具（SearchManualTool 可用）");
        System.out.println("─".repeat(78));

        try (SearchManualTool tool = new SearchManualTool()) {
            LangChain4jAgentDemo.ManualTools manualTools =
                    new LangChain4jAgentDemo.ManualTools(tool);

            LangChain4jAgentDemo.Assistant withTool =
                    AiServices.builder(LangChain4jAgentDemo.Assistant.class)
                            .chatModel(model)
                            .tools(manualTools)
                            .build();

            long t2 = System.currentTimeMillis();
            String answer = withTool.chat(QUESTION);
            long t3 = System.currentTimeMillis();

            System.out.println(answer);
            System.out.printf("%n耗时: %.1f 秒%n", (t3 - t2) / 1000.0);
        }

        System.out.println();
        System.out.println("对比结论：");
        System.out.println("  · 工具不是「锦上添花」，它是模型获取私有知识的唯一通道");
        System.out.println("  · 框架不提供知识，只提供调用工具的流程");
    }

    private NoToolDemo() {
    }
}
