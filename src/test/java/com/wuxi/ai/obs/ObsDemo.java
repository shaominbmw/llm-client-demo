package com.wuxi.ai.obs;

import com.wuxi.ai.model.AskResponse;
import com.wuxi.ai.service.RagService;

/**
 * 4.4 可观测性：跑一次问答，看看它有没有出现在 Langfuse 里。
 *
 * 需要先设好环境变量（不在代码里写 key）：
 *   LANGFUSE_HOST         默认 http://localhost:3000
 *   LANGFUSE_PUBLIC_KEY   pk-lf-...
 *   LANGFUSE_SECRET_KEY   sk-lf-...
 *
 * 运行：
 *   mvn -q exec:java -Dexec.mainClass=com.wuxi.ai.obs.ObsDemo
 * 也可以带一个问题参数：
 *   ... -Dexec.args="EC3-C 控制柜的防护等级是多少"
 */
public final class ObsDemo {

    public static void main(String[] args) throws Exception {
        String question = args.length > 0 ? args[0] : "EC3-C 控制柜的防护等级是多少";

        System.out.println("Langfuse tracer 已配置: " + (LangfuseTracer.fromEnv() != null));
        System.out.println("问题: " + question);

        try (RagService service = new RagService()) {
            long t0 = System.currentTimeMillis();
            AskResponse resp = service.ask(question, 5);
            long took = System.currentTimeMillis() - t0;

            String answer = resp.answer() == null ? "" : resp.answer().replace('\n', ' ');
            System.out.println("答案: " + (answer.length() > 200 ? answer.substring(0, 200) + "…" : answer));
            System.out.printf("confidence=%s topScore=%.3f tokens=%d took=%dms%n",
                    resp.confidence(), resp.topScore(), resp.tokens(), took);
            System.out.printf("分段耗时: embed=%dms search=%dms rerank=%dms llm=%dms%n",
                    resp.embedMs(), resp.searchMs(), resp.rerankMs(), resp.llmMs());
            System.out.println("→ 已上报到 Langfuse（打开 http://localhost:3000 的 Traces 查看）");
        }
    }

    private ObsDemo() {
    }
}
