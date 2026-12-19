package com.wuxi.ai.agent;


import com.wuxi.ai.mcp.SearchManualTool;
import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmClientRegistry;
import com.wuxi.ai.llm.LlmConfig;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.ToolLoop;
import com.wuxi.ai.llm.ToolRegistry;

import java.util.List;

/**
 * 最小 Agent：给模型一个「检索手册」工具，让它自己决定查几次。
 *
 * ── 和普通 RAG 的区别 ──
 *   普通 RAG：问题 → 检索一次 → 生成答案（固定流程）
 *   Agent：  问题 → 模型想「我先查 A」→ 查 → 看结果 → 想「还要查 B」→ 查 → 回答
 *
 *   差别在处理「需要多次检索」的问题，比如：
 *     「ER50 和 EC3-C 的防护等级分别是多少？」
 *   普通 RAG 只会检索一次，拿到一本手册的内容就作答，另一本根本没查。
 *
 * ── 这是 ReAct 模式 ──
 *   Thought（模型自己推理，不在 trace 里）→ Action（调工具）→ Observation（工具返回）
 *   循环直到模型认为信息够了。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentDemo
 * 指定问题：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.AgentDemo -Dexec.args="ER50和EC3-C的防护等级分别是多少"
 */
public final class AgentDemo {

    private static final String DEFAULT_QUESTION =
            "ER50-2700 机器人和 EC3-C 控制柜的防护等级分别是多少？";

    public static void main(String[] args) throws Exception {
        String question = args.length > 0 ? String.join(" ", args) : DEFAULT_QUESTION;

        LlmConfig config = LlmConfig.load();
        LlmClient client = LlmClientRegistry.from(config).resolve(null);

        System.out.println("==== 最小 Agent ====");
        System.out.println("问题: " + question);
        System.out.println("模型: " + client.provider() + " / " + client.defaultModel());
        System.out.println();

        try (SearchManualTool tool = new SearchManualTool()) {
            System.out.println("知识库: " + tool.corpusSize() + " 个片段");
            System.out.println();
            System.out.println("── 执行轨迹 ──");

            ToolRegistry registry = new ToolRegistry(List.of(tool));
            ToolLoop loop = new ToolLoop(client, registry, 8, msg -> System.out.println("  " + msg));

            List<Msg> messages = List.of(
                    Msg.system("""
                            你是工业机器人设备维护助手，服务一线维修工。

                            回答规则：
                            1. 回答前必须调用 search_manual 工具查阅手册，不要凭记忆回答
                            2. 问题涉及多个型号/对象时，要分别检索，不要只查一个
                            3. 第一次没查到时，换一个更具体的查询词重试
                            4. 确实找不到就说"资料中未提及"，不要编造
                            5. 回答末尾标注出处，例如「依据：P16 表格」"""),
                    Msg.user(question));

            long t0 = System.currentTimeMillis();
            ToolLoop.Result result = loop.run(LlmRequest.of(messages)
                    .withTemperature(0.1)
                    .withMaxTokens(1500));
            long cost = System.currentTimeMillis() - t0;

            System.out.println();
            System.out.println("── 最终回答 ──");
            System.out.println(result.text());
            System.out.println();
            System.out.printf("── 统计：%d 步，%d tokens，%.1f 秒 ──%n",
                    result.steps(), result.totalTokens(), cost / 1000.0);
        }
    }

    private AgentDemo() {
    }
}
