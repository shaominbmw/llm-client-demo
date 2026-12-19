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
 * 护栏演示：故意把预算调小，看 Agent 如何优雅收尾。
 *
 * 三个场景：
 *   ① 正常预算    → 模型查两次，给出完整答案
 *   ② 步数只给 1  → 触发 MAX_STEPS，但仍返回"已查到的信息"
 *   ③ 超时给 2 秒 → 触发 TIMEOUT，同样优雅收尾
 *
 * 对比教学版 ToolLoop：同样的情况它会直接抛异常，用户什么都拿不到。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentGuardDemo
 */
public final class AgentGuardDemo {

    private static final String QUESTION =
            "ER50-2700 机器人和 EC3-C 控制柜的防护等级分别是多少？";

    private static final String SYSTEM = """
            你是工业机器人设备维护助手。
            回答前必须调用 search_manual 工具查阅手册。
            问题涉及多个型号时，要分别检索。
            找不到就说"资料中未提及"，不要编造。""";

    public static void main(String[] args) throws Exception {
        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        try (SearchManualTool tool = new SearchManualTool()) {
            ToolRegistry registry = new ToolRegistry(List.of(tool));
            List<Msg> messages = List.of(Msg.system(SYSTEM), Msg.user(QUESTION));

            runCase("① 正常预算（8 步 / 60 秒）", client, registry,
                    new AgentRunner(client, registry, 8, 60_000, 3,
                            AgentRunner.ALLOW_ALL, System.out::println));

            runCase("② 步数压缩到 1 步", client, registry,
                    new AgentRunner(client, registry, 1, 60_000, 3,
                            AgentRunner.ALLOW_ALL, System.out::println));

            runCase("③ 超时压缩到 2 秒", client, registry,
                    new AgentRunner(client, registry, 8, 2_000, 3,
                            AgentRunner.ALLOW_ALL, System.out::println));
        }
    }

    private static void runCase(String title, LlmClient client, ToolRegistry registry,
                                AgentRunner runner) {
        System.out.println();
        System.out.println("=".repeat(80));
        System.out.println(title);
        System.out.println("=".repeat(80));
        System.out.println("问题: " + QUESTION);
        System.out.println();

        AgentRunner.Run run = runner.run(LlmRequest.of(
                List.of(Msg.system(SYSTEM), Msg.user(QUESTION)))
                .withTemperature(0.1)
                .withMaxTokens(1200));

        System.out.println();
        System.out.println("── 结果 ──");
        System.out.println(run.answer());
        System.out.println();
        System.out.printf("停止原因: %s（%s）%n", run.stopReason(), run.stopReason().label());
        System.out.printf("执行统计: %d 轮，%d 次工具调用（拦截 %d 次），%d tokens，%.1f 秒%n",
                run.steps().size(), run.toolCallCount(), run.blockedCount(),
                run.totalTokens(), run.elapsedMs() / 1000.0);
    }

    private AgentGuardDemo() {
    }
}
