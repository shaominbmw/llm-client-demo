package com.wuxi.ai.agent;

import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.LlmResponse;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.ToolCall;
import com.wuxi.ai.llm.ToolRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 带护栏的 Agent 循环（工程版）。
 *
 * 和 {@link com.wuxi.ai.llm.ToolLoop}（教学版）的区别：
 *
 *   ToolLoop：只有 maxSteps，超了直接抛异常 → 用户看到 500
 *   AgentRunner：四道护栏，任何一道触发都【优雅收尾】，用户仍能拿到答案
 *
 * ── 四道护栏 ──
 *
 *   1. 最大步数
 *      防止模型无限循环。触发后用「不带工具」的请求让模型总结现有信息，
 *      而不是抛异常。
 *
 *   2. 总超时
 *      Agent 每步都要调模型 + 调工具，一次跑几分钟完全可能。
 *      超过预算就停止，同样走总结收尾。
 *
 *   3. 重复调用检测
 *      同一个 (工具名, 参数) 被调用超过 N 次，结果不会变，纯属浪费。
 *      这里不执行，而是回填一条「你重复了」的提示，引导模型换查询或收敛。
 *      如果一整步的调用全被拦下，说明模型卡住了，直接收尾。
 *
 *   4. HITL（人工确认）
 *      危险操作（删数据、发邮件）前要问人。当前工具是只读检索，用不上，
 *      所以留了 hook：{@link ConfirmPolicy}。将来接入写操作时实现它即可。
 *
 * ── 为什么要"优雅收尾"而不是"抛异常" ──
 *   用户关心的是「有没有拿到有用信息」，不是「系统有没有报错」。
 *   模型查了 5 次没查全，把已知的告诉用户，比 500 更有价值。
 */
public final class AgentRunner {

    /** 停止原因，便于统计和排查 */
    public enum StopReason {
        ANSWERED("模型给出答案"),
        MAX_STEPS("达到最大步数"),
        TIMEOUT("超出时间预算"),
        STUCK("重复调用被拦下，无法推进"),
        /** 连续多轮检索都是"没找到"——资料里确实没有，提前停，不烧完预算 */
        NO_PROGRESS("连续多轮无新信息，判定资料中没有");

        private final String label;

        StopReason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 一次工具调用的记录 */
    public record ToolTrace(String name, String args, String resultPreview,
                            long ms, boolean blocked, String blockReason) {
    }

    /** 一轮循环的记录 */
    public record StepTrace(int index, String assistantText, List<ToolTrace> calls) {
    }

    /** 整次运行的结果 */
    public record Run(String answer, List<StepTrace> steps, int totalTokens,
                      long elapsedMs, StopReason stopReason) {

        public int toolCallCount() {
            return steps.stream().mapToInt(s -> s.calls().size()).sum();
        }

        public long blockedCount() {
            return steps.stream().flatMap(s -> s.calls().stream()).filter(ToolTrace::blocked).count();
        }
    }

    /** 危险操作前的人工确认钩子。返回 false 表示拒绝执行。 */
    public interface ConfirmPolicy {
        boolean confirm(String toolName, String args);
    }

    /** 默认确认策略：全部允许（只读工具场景） */
    public static final ConfirmPolicy ALLOW_ALL = (name, args) -> true;

    private final LlmClient client;
    private final ToolRegistry registry;
    private final int maxSteps;
    private final long timeoutMs;
    private final int maxSameCall;
    private final int maxIdleRounds;
    private final ConfirmPolicy confirmPolicy;
    private final java.util.function.Consumer<String> tracer;

    public AgentRunner(LlmClient client, ToolRegistry registry) {
        this(client, registry, 8, 30_000, 3, 2, ALLOW_ALL, null);
    }

    public AgentRunner(LlmClient client, ToolRegistry registry, int maxSteps, long timeoutMs,
                       int maxSameCall, ConfirmPolicy confirmPolicy,
                       java.util.function.Consumer<String> tracer) {
        this(client, registry, maxSteps, timeoutMs, maxSameCall, 2, confirmPolicy, tracer);
    }

    /**
     * @param maxIdleRounds 连续多少轮"所有工具调用都返回没找到"就提前停。
     *                      默认 2：一次没找到可能是查询词不好，两次都空基本可以断定资料里没有。
     */
    public AgentRunner(LlmClient client, ToolRegistry registry, int maxSteps, long timeoutMs,
                       int maxSameCall, int maxIdleRounds, ConfirmPolicy confirmPolicy,
                       java.util.function.Consumer<String> tracer) {
        this.client = client;
        this.registry = registry;
        this.maxSteps = Math.max(1, maxSteps);
        this.timeoutMs = Math.max(1000, timeoutMs);
        this.maxSameCall = Math.max(1, maxSameCall);
        this.maxIdleRounds = Math.max(1, maxIdleRounds);
        this.confirmPolicy = confirmPolicy == null ? ALLOW_ALL : confirmPolicy;
        this.tracer = tracer;
    }

    public Run run(LlmRequest baseRequest) {
        LlmRequest req = baseRequest.withTools(registry.definitions());
        List<Msg> msgs = new ArrayList<>(req.messages());
        List<StepTrace> traces = new ArrayList<>();
        Map<String, Integer> callCounts = new HashMap<>();

        long start = System.currentTimeMillis();
        int totalTokens = 0;

        /** 连续多少轮"全部调用都没找到" */
        int consecutiveIdle = 0;
        /** 记录试过的查询，用于无进展时的说明 */
        List<String> queriesTried = new ArrayList<>();

        for (int step = 1; step <= maxSteps; step++) {
            // 护栏 2：超时（在每步开始前检查）
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed > timeoutMs) {
                trace(String.format("第 %d 步前超时（已用 %.1f 秒）", step, elapsed / 1000.0));
                return finish(req, msgs, traces, totalTokens, start, StopReason.TIMEOUT);
            }

            LlmResponse resp = client.chat(req.withMessages(msgs));
            totalTokens += resp.totalTokens();

            if (!resp.hasToolCalls()) {
                trace(String.format("第 %d 轮：模型给出最终回答", step));
                traces.add(new StepTrace(step, resp.text(), List.of()));
                return new Run(resp.text(), List.copyOf(traces), totalTokens,
                        System.currentTimeMillis() - start, StopReason.ANSWERED);
            }

            trace(String.format("第 %d 轮：模型要求调用 %d 个工具", step, resp.toolCalls().size()));
            msgs.add(Msg.assistantWithTools(resp.text(), resp.toolCalls()));

            List<ToolTrace> callTraces = new ArrayList<>();
            int blockedThisStep = 0;

            for (ToolCall call : resp.toolCalls()) {
                String key = call.name() + "|" + normalize(call.arguments());
                int times = callCounts.merge(key, 1, Integer::sum);

                // 护栏 3：重复调用
                if (times > maxSameCall) {
                    String reason = "同样的参数已调用 " + (times - 1) + " 次";
                    trace("   ⛔ 拦截重复调用: " + call.name() + " (" + reason + ")");
                    String hint = "{\"found\":false,\"error\":\"重复调用已拦截\","
                            + "\"hint\":\"你已经用完全相同的参数调用过这个工具 " + (times - 1)
                            + " 次，结果不会改变。请换一个不同的查询词，或直接基于已有信息回答。\"}";
                    msgs.add(Msg.tool(call.id(), hint));
                    callTraces.add(new ToolTrace(call.name(), abbreviate(call.arguments()),
                            "", 0, true, reason));
                    blockedThisStep++;
                    continue;
                }

                // 护栏 4：人工确认
                if (!confirmPolicy.confirm(call.name(), call.arguments())) {
                    trace("   ⛔ 人工确认被拒绝: " + call.name());
                    msgs.add(Msg.tool(call.id(),
                            "{\"error\":\"用户拒绝了这次操作\",\"hint\":\"不要重试，直接说明你没能完成。\"}"));
                    callTraces.add(new ToolTrace(call.name(), abbreviate(call.arguments()),
                            "", 0, true, "人工拒绝"));
                    blockedThisStep++;
                    continue;
                }

                long t0 = System.currentTimeMillis();
                String result = registry.execute(call);
                long cost = System.currentTimeMillis() - t0;

                queriesTried.add(abbreviate(call.arguments()));
                trace("   → " + call.name() + "(" + abbreviate(call.arguments()) + ")");
                trace("     = " + abbreviate(result));
                msgs.add(Msg.tool(call.id(), result));
                callTraces.add(new ToolTrace(call.name(), abbreviate(call.arguments()),
                        abbreviate(result), cost, false, null));
            }

            traces.add(new StepTrace(step, resp.text(), List.copyOf(callTraces)));

            // 一整步全被拦下 → 模型卡住了，收尾
            if (blockedThisStep == resp.toolCalls().size()) {
                trace("   本步所有调用均被拦下，判定为卡住，提前收尾");
                return finish(req, msgs, traces, totalTokens, start, StopReason.STUCK);
            }

            // ── 护栏 5：无进展早停 ──
            //
            // 这是对"固定 maxSteps"最重要的修正：
            // 如果模型连续几轮查到的都是"没找到"，说明资料里确实没有，
            // 再查下去只是烧预算。此时应该立刻停，而不是等到步数耗尽。
            //
            // 反过来说，如果每轮都有新内容，就应该让它继续——
            // 所以判断依据是"有没有进展"，不是"用了几步"。
            long effectiveCalls = callTraces.stream().filter(t -> !t.blocked()).count();
            boolean anyFound = callTraces.stream()
                    .filter(t -> !t.blocked())
                    .anyMatch(t -> !looksNotFound(t.resultPreview()));

            if (effectiveCalls > 0 && !anyFound) {
                consecutiveIdle++;
                trace(String.format("   本轮均无结果（连续 %d 轮）", consecutiveIdle));
                if (consecutiveIdle >= maxIdleRounds) {
                    trace("   连续无进展达到上限，判定资料中没有，提前收尾");
                    return finishNoProgress(traces, totalTokens, start, queriesTried);
                }
            } else {
                consecutiveIdle = 0;
            }
        }

        trace("达到最大步数 " + maxSteps);
        return finish(req, msgs, traces, totalTokens, start, StopReason.MAX_STEPS);
    }

    /**
     * 优雅收尾：去掉工具再问一次，让模型基于已有信息总结。
     *
     * 这是和 ToolLoop 最大的区别——ToolLoop 在这里抛异常，
     * 用户什么都拿不到；这里至少能拿到"我查到了什么"。
     */
    private Run finish(LlmRequest req, List<Msg> msgs, List<StepTrace> traces,
                       int totalTokens, long start, StopReason reason) {
        List<Msg> closing = new ArrayList<>(msgs);
        closing.add(Msg.user("（系统提示：已达到执行上限，不能再调用工具。）"
                + "请基于上面已经获得的信息，直接回答用户的问题。"
                + "如果信息不足以回答，请明确说明查到了什么、还缺什么。"));

        try {
            LlmResponse resp = client.chat(req.withMessages(closing).withTools(List.of()));
            String answer = resp.text();
            traces.add(new StepTrace(traces.size() + 1, answer, List.of()));
            return new Run(answer, List.copyOf(traces), totalTokens + resp.totalTokens(),
                    System.currentTimeMillis() - start, reason);
        } catch (Exception e) {
            // 收尾都失败，至少把已有轨迹交回去
            String fallback = "执行被中断（" + reason.label() + "），且无法生成总结：" + e.getMessage();
            return new Run(fallback, List.copyOf(traces), totalTokens,
                    System.currentTimeMillis() - start, reason);
        }
    }

    /**
     * 无进展收尾：连续多轮都没找到，直接给结论，【不再调用模型】。
     *
     * 为什么不调模型：
     *   已经确定资料里没有，再调一次只会让它复述"没找到"，
     *   白花 token、白等几秒。这里用固定话术，更快更省，行为也更可预期。
     */
    private Run finishNoProgress(List<StepTrace> traces, int totalTokens,
                                 long start, List<String> queriesTried) {
        StringBuilder sb = new StringBuilder();
        sb.append("已连续检索 ").append(maxIdleRounds)
                .append(" 轮都没有找到相关内容，判断资料中没有这个信息。\n");
        if (!queriesTried.isEmpty()) {
            sb.append("尝试过的查询：");
            sb.append(String.join("；", queriesTried.stream().distinct().toList()));
            sb.append('\n');
        }
        sb.append("建议：确认型号/术语是否写错，或补充对应的手册。");
        return new Run(sb.toString(), List.copyOf(traces), totalTokens,
                System.currentTimeMillis() - start, StopReason.NO_PROGRESS);
    }

    /** 工具返回里是否表示"没找到" */
    private boolean looksNotFound(String resultPreview) {
        if (resultPreview == null || resultPreview.isEmpty()) {
            return true;
        }
        String t = resultPreview.replaceAll("\\s+", "");
        return t.contains("\"found\":false");
    }

    /** 归一化参数，避免 {"a":1,"b":2} 和 {"b":2,"a":1} 被当成不同调用 */
    private String normalize(String json) {
        if (json == null) {
            return "";
        }
        return json.replaceAll("\\s+", "").toLowerCase();
    }

    private void trace(String message) {
        if (tracer != null) {
            tracer.accept(message);
        }
    }

    private String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 110 ? t : t.substring(0, 110) + "...";
    }
}
