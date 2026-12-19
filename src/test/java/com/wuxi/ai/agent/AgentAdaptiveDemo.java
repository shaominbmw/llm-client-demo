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
 * 证明：查询次数是模型自己决定的，maxSteps 只是天花板。
 *
 * 三个难度递增的问题，用【完全相同】的配置（maxSteps=8）。
 * 如果次数是 maxSteps 决定的，三个问题应该都跑 8 轮；
 * 如果次数是模型决定的，三个问题应该跑不同轮数。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentAdaptiveDemo
 */
public final class AgentAdaptiveDemo {

    private record Case(String label, String question) {
    }

    private static final List<Case> CASES = List.of(
            new Case("简单（单一事实）", "J1轴的最大动作范围是多少？"),
            new Case("中等（两个型号对比）",
                    "ER50-2700 机器人和 EC3-C 控制柜的防护等级分别是多少？"),
            new Case("困难（需要串行追问）",
                    "EC3-C 控制柜的防护等级是多少？如果现场粉尘比较大，需要做什么额外防护？")
    );

    private static final String SYSTEM = """
            你是工业机器人设备维护助手。
            回答前必须调用 search_manual 工具查阅手册。
            信息不够时可以多次检索，换不同的查询词。
            信息足够时直接回答，不要为了凑步骤而重复检索。
            找不到就说"资料中未提及"，不要编造。""";

    public static void main(String[] args) throws Exception {
        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        System.out.println("==== 自适应查询次数验证 ====");
        System.out.println("配置固定: maxSteps=8, timeout=90s（三者完全相同）");
        System.out.println();

        try (SearchManualTool tool = new SearchManualTool()) {
            ToolRegistry registry = new ToolRegistry(List.of(tool));

            for (Case c : CASES) {
                System.out.println("=".repeat(78));
                System.out.println("【" + c.label() + "】" + c.question());
                System.out.println();

                AgentRunner runner = new AgentRunner(client, registry,
                        8, 90_000, 3, AgentRunner.ALLOW_ALL, null);

                AgentRunner.Run run = runner.run(LlmRequest.of(
                        List.of(Msg.system(SYSTEM), Msg.user(c.question())))
                        .withTemperature(0.1)
                        .withMaxTokens(1200));

                System.out.println("轨迹：");
                for (AgentRunner.StepTrace step : run.steps()) {
                    if (step.calls().isEmpty()) {
                        System.out.printf("  第 %d 轮：给出最终回答%n", step.index());
                    } else {
                        System.out.printf("  第 %d 轮：调用 %d 个工具%n",
                                step.index(), step.calls().size());
                        for (AgentRunner.ToolTrace t : step.calls()) {
                            System.out.printf("      %s(%s)%n", t.name(), t.args());
                        }
                    }
                }
                System.out.println();
                System.out.printf("实际轮数: %d（上限 8）｜ 工具调用: %d 次 ｜ %d tokens ｜ %.1f 秒%n",
                        run.steps().size(), run.toolCallCount(),
                        run.totalTokens(), run.elapsedMs() / 1000.0);
                String ans = run.answer() == null ? "" : run.answer().replaceAll("\\s+", " ");
                System.out.println("回答摘要: " + (ans.length() > 100 ? ans.substring(0, 100) + "…" : ans));
                System.out.println();
            }

            System.out.println("结论：如果三个问题的轮数不同，说明查询次数由模型决定，");
            System.out.println("      maxSteps 只在天花板处起作用。");
        }
    }

    private AgentAdaptiveDemo() {
    }
}
