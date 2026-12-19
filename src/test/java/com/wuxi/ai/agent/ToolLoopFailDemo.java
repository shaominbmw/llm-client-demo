package com.wuxi.ai.agent;


import com.wuxi.ai.mcp.SearchManualTool;
import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmClientRegistry;
import com.wuxi.ai.llm.LlmConfig;
import com.wuxi.ai.llm.LlmException;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.ToolLoop;
import com.wuxi.ai.llm.ToolRegistry;

import java.util.List;

/**
 * 实测教学版 ToolLoop 在「步数不够」时的行为。
 *
 * ── 为什么要单独写这个 ──
 *   之前在 AgentGuardDemo 里断言「ToolLoop 超步数会抛异常，用户什么都拿不到」，
 *   但那只是读代码推出来的，没有实跑。
 *   这个类把它跑出来，用事实代替推断。
 *
 * 同样的问题、同样的步数上限（1 步），对比：
 *   ToolLoop    → ?
 *   AgentRunner → 优雅收尾，返回已查到的信息（已在 AgentGuardDemo 场景②验证）
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.ToolLoopFailDemo
 */
public final class ToolLoopFailDemo {

    private static final String QUESTION =
            "ER50-2700 机器人和 EC3-C 控制柜的防护等级分别是多少？";

    private static final String SYSTEM = """
            你是工业机器人设备维护助手。
            回答前必须调用 search_manual 工具查阅手册。
            问题涉及多个型号时，要分别检索。""";

    public static void main(String[] args) throws Exception {
        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        System.out.println("==== ToolLoop 步数不足时的实测 ====");
        System.out.println("问题: " + QUESTION);
        System.out.println("maxSteps = 1（故意不够）");
        System.out.println();
        System.out.println("── 执行轨迹 ──");

        try (SearchManualTool tool = new SearchManualTool()) {
            ToolRegistry registry = new ToolRegistry(List.of(tool));
            ToolLoop loop = new ToolLoop(client, registry, 1, System.out::println);

            try {
                ToolLoop.Result r = loop.run(LlmRequest.of(
                        List.of(Msg.system(SYSTEM), Msg.user(QUESTION)))
                        .withTemperature(0.1)
                        .withMaxTokens(1200));

                System.out.println();
                System.out.println("意外：没有抛异常，返回了答案：");
                System.out.println(r.text());
            } catch (LlmException e) {
                System.out.println();
                System.out.println("── 结果 ──");
                System.out.println("❌ 抛出异常: " + e.kind() + " / " + e.getMessage());
                System.out.println();
                System.out.println("如果这是 Web 接口，用户会看到 500 错误，");
                System.out.println("前面两次检索拿到的数据全部丢失——尽管它们就在内存里。");
            }
        }
    }

    private ToolLoopFailDemo() {
    }
}
