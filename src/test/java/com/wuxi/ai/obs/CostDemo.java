package com.wuxi.ai.obs;

import com.wuxi.ai.model.AskResponse;
import com.wuxi.ai.service.RagService;

/**
 * 4.5 成本优化演示：语义缓存 + 模型分级路由。
 *
 * 看三件事：
 *   1. 同一个问题问第二次 → cacheHit=true，tokens=0，耗时只有向量化
 *   2. 换个标点（相似 0.99）→ 也命中；但 J1 vs J2（相似 0.91）绝不能命中
 *   3. 高置信问题 → deepseek-flash（便宜）；低置信问题（topScore < 0.7）→ deepseek-v4-pro
 */
public final class CostDemo {

    public static void main(String[] args) throws Exception {
        System.out.println("==== 4.5 成本优化演示 ====");
        System.out.println("环境变量: RAG_CACHE_ENABLED=" + System.getenv("RAG_CACHE_ENABLED")
                + " RAG_CACHE_THRESHOLD=" + System.getenv("RAG_CACHE_THRESHOLD")
                + " RAG_ROUTING=" + System.getenv("RAG_ROUTING"));
        System.out.println();

        try (RagService service = new RagService()) {
            ask(service, "第 1 次：EC3-C 控制柜防护等级", "EC3-C 控制柜的防护等级是多少");
            ask(service, "第 2 次：同一个问题", "EC3-C 控制柜的防护等级是多少");
            ask(service, "第 3 次：加个问号（相似 0.99）", "EC3-C 控制柜的防护等级是多少？");
            System.out.println();
            ask(service, "J1 轴（最大动作范围）", "J1轴的最大动作范围是多少");
            ask(service, "J2 轴（相似 0.91，不能命中）", "J2轴的最大动作范围是多少");
            System.out.println();
            ask(service, "低置信问题 SK-9999（走强模型）", "SK-9999 型号机器人的防护等级是多少");
        }
    }

    private static void ask(RagService service, String label, String question) throws Exception {
        long t0 = System.currentTimeMillis();
        AskResponse r = service.ask(question, 5);
        long ms = System.currentTimeMillis() - t0;
        System.out.printf("  %-30s cacheHit=%-5s model=%-18s tokens=%-5d total=%6dms top=%.3f%n",
                label, r.cacheHit(), r.model(), r.tokens(), ms, r.topScore());
    }

    private CostDemo() {
    }
}
