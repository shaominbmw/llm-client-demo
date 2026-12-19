package com.wuxi.ai.agent;


import com.wuxi.ai.mcp.SearchManualTool;
import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmClientRegistry;
import com.wuxi.ai.llm.LlmConfig;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.ToolRegistry;

import java.util.List;

/**
 * 演示「无进展早停」：固定 maxSteps 的缺陷，以及怎么补。
 *
 * 同样问一个资料里根本没有的型号，两种配置对比：
 *   ① 只有 maxSteps=8  → 模型可能一直换词试，烧到步数上限
 *   ② maxSteps=8 + 连续 2 轮无结果即停 → 第 2 轮就收手，给出确定结论
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentNoProgressDemo
 */
public final class AgentNoProgressDemo {

    private static final String QUESTION = "SK-9999 型号机器人的防护等级是多少？";

    private static final String SYSTEM = """
            你是工业机器人设备维护助手。
            回答前必须调用 search_manual 工具查阅手册。
            找不到就说"资料中未提及"，不要编造。""";

    public static void main(String[] args) throws Exception {
        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        try (SearchManualTool tool = new SearchManualTool()) {
            ToolRegistry registry = new ToolRegistry(List.of(tool));

            System.out.println("==== 无进展早停对比 ====");
            System.out.println("问题: " + QUESTION);
            System.out.println();

            // ① 关闭早停（maxIdleRounds 设得很大，等于不启用）
            run(client, registry, "① 只有 maxSteps=8（关闭早停）", 8, 99);
            // ② 连续 2 轮无结果即停（推荐配置）
            run(client, registry, "② maxSteps=8 + 连续 2 轮无结果即停", 8, 2);
            // ③ 连续 1 轮无结果即停（激进，用来验证机制确实会触发）
            run(client, registry, "③ maxSteps=8 + 连续 1 轮无结果即停", 8, 1);
        }
    }

    private static void run(LlmClient client, ToolRegistry registry, String title,
                            int maxSteps, int maxIdleRounds) {
        System.out.println("─".repeat(78));
        System.out.println(title);
        System.out.println("─".repeat(78));

        AgentRunner runner = new AgentRunner(client, registry,
                maxSteps, 90_000, 3, maxIdleRounds, AgentRunner.ALLOW_ALL, System.out::println);

        AgentRunner.Run run = runner.run(LlmRequest.of(
                List.of(Msg.system(SYSTEM), Msg.user(QUESTION)))
                .withTemperature(0.1)
                .withMaxTokens(800));

        System.out.println();
        System.out.println("结果: " + run.answer().replaceAll("\\s+", " "));
        System.out.println();
        System.out.printf("停止原因: %s ｜ %d 轮 ｜ %d 次调用 ｜ %d tokens ｜ %.1f 秒%n%n",
                run.stopReason(), run.steps().size(), run.toolCallCount(),
                run.totalTokens(), run.elapsedMs() / 1000.0);
    }

    private AgentNoProgressDemo() {
    }
}
