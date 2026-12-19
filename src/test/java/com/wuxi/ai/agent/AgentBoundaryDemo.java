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
 * 边界测试：问一个知识库里【根本不存在】的型号，看 Agent 会不会卡住。
 *
 * 这是对护栏最真实的考验：
 *   正常的型号，模型查一次就拿到结果，循环很干净。
 *   不存在的型号，模型会不断换词重试——正是死循环的高发场景。
 *
 * 这里把 maxSameCall 压到 2（默认 3），让拦截更容易触发。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentBoundaryDemo
 */
public final class AgentBoundaryDemo {

    private static final String QUESTION = "SK-9999 型号机器人的防护等级是多少？";

    private static final String SYSTEM = """
            你是工业机器人设备维护助手。
            回答前必须调用 search_manual 工具查阅手册。
            找不到就说"资料中未提及"，不要编造。""";

    public static void main(String[] args) throws Exception {
        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        System.out.println("==== 边界测试：不存在的型号 ====");
        System.out.println("问题: " + QUESTION);
        System.out.println("参数: 最多 6 步 / 90 秒预算 / 同一调用最多 2 次");
        System.out.println();
        System.out.println("── 执行轨迹 ──");

        try (SearchManualTool tool = new SearchManualTool()) {
            ToolRegistry registry = new ToolRegistry(List.of(tool));
            AgentRunner runner = new AgentRunner(client, registry,
                    6, 90_000, 2, AgentRunner.ALLOW_ALL, System.out::println);

            AgentRunner.Run run = runner.run(LlmRequest.of(
                    List.of(Msg.system(SYSTEM), Msg.user(QUESTION)))
                    .withTemperature(0.1)
                    .withMaxTokens(1000));

            System.out.println();
            System.out.println("── 结果 ──");
            System.out.println(run.answer());
            System.out.println();
            System.out.printf("停止原因: %s（%s）%n", run.stopReason(), run.stopReason().label());
            System.out.printf("统计: %d 轮，%d 次工具调用（拦截 %d 次），%d tokens，%.1f 秒%n",
                    run.steps().size(), run.toolCallCount(), run.blockedCount(),
                    run.totalTokens(), run.elapsedMs() / 1000.0);
        }
    }

    private AgentBoundaryDemo() {
    }
}
