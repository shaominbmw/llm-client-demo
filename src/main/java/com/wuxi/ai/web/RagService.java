package com.wuxi.ai.web;

import com.wuxi.ai.llm.LlmClient;
import com.wuxi.ai.llm.LlmClientRegistry;
import com.wuxi.ai.llm.LlmConfig;
import com.wuxi.ai.llm.LlmException;
import com.wuxi.ai.llm.LlmRequest;
import com.wuxi.ai.llm.LlmResponse;
import com.wuxi.ai.llm.Msg;
import com.wuxi.ai.llm.PromptTemplate;
import com.wuxi.ai.rag.Embedder;
import com.wuxi.ai.rag.HttpReranker;
import com.wuxi.ai.rag.HybridSearcher;
import com.wuxi.ai.rag.OpenAiCompatibleEmbedder;
import com.wuxi.ai.rag.PgVectorStore;
import com.wuxi.ai.rag.Reranker;
import com.wuxi.ai.rag.RetrievalPipeline;

import java.util.ArrayList;
import java.util.List;

/**
 * RAG 业务逻辑：检索 + 生成。
 *
 * 和 HTTP 层完全解耦——换成 Spring Boot 或 CLI，这个类一行不用改。
 *
 * 检索走两阶段（这是实测出来的最优配置）：
 *   问题 → 向量召回 10 条 → 精排挑 5 条 → 拼上下文 → 调大模型 → 答案 + 引用
 *
 * ⚠️ 为什么召回数只有 10，不是 20：
 *   实测 20 条时 Hit@1 = 80%、精排 8 秒；10 条时 Hit@1 = 90%、精排 5.8 秒。
 *   候选给多了，精排反而被大量"看起来相关"的块干扰。
 *
 * ⚠️ 为什么精排是必需的，不是可选项：
 *   加入表格 chunk 后，候选池里出现大量语义相近的短块，
 *   纯向量排序的 Hit@1 会从 80% 掉到 40%。
 *   只有精排能把这些短块重新判断，恢复到 90%。
 *
 * ⚠️ 精排服务不可用时降级：
 *   降级为纯召回（Top 5），准确率下降但不至于整个问答失败。
 *   工厂现场服务重启时用户不该看到 500。
 */
public final class RagService implements AutoCloseable {

    /** 每段参考资料最多塞多少字，控制 token 消耗 */
    private static final int MAX_SNIPPET_CHARS = 600;

    /** 精排候选池大小（实测最优） */
    private static final int RECALL_N = 10;

    /** 最终给模型的资料条数 */
    private static final int TOP_K = 5;

    private final Embedder embedder;
    private final PgVectorStore store;
    private final LlmClient llm;
    private final PromptTemplate template;

    /** 带精排的管道 */
    private final RetrievalPipeline fullPipeline;
    /** 降级管道（纯召回），精排挂了时用 */
    private final RetrievalPipeline fallbackPipeline;

    public RagService() throws Exception {
        this.embedder = OpenAiCompatibleEmbedder.local();
        this.store = PgVectorStore.local();

        LlmConfig config = LlmConfig.load();
        LlmClientRegistry registry = LlmClientRegistry.from(config);
        this.llm = registry.resolve(null);

        HybridSearcher recall = new HybridSearcher(store, embedder).weights(1.0, 0.0);
        Reranker reranker = HttpReranker.local();
        this.fullPipeline = new RetrievalPipeline(recall, reranker, RECALL_N, TOP_K);
        this.fallbackPipeline = new RetrievalPipeline(recall, null, TOP_K, TOP_K);

        this.template = PromptTemplate.create()
                .role("""
                        你是工业机器人设备维护助手，服务对象是一线维修工和操作工。
                        你的回答会直接用于现场作业，必须准确、可执行。""")
                .task("""
                        仅依据【参考资料】回答用户的问题。
                        如果参考资料里找不到答案，就明确说"资料中未提及"。""")
                .constraint(
                        "只能使用参考资料中的信息，禁止凭常识或经验补充",
                        "资料中没有答案时，直接回答「资料中未提及」，绝对不要猜测",
                        "每句关键结论后面用 [1] [2] 标注引用的资料编号",
                        "用简洁的中文，先给结论，再给必要说明和步骤",
                        "涉及数值、型号、规格时必须原样引用，不要改写",
                        "如果资料提到相关图示，在末尾提示「见 P页码 图示」")
                .outputFormat("""
                        先给一句话结论。
                        需要时用编号列出步骤或要点。
                        末尾另起一行写「依据：[1] [2]」""");
    }

    public LlmClient llm() {
        return llm;
    }

    /** 知识库里的 chunk 总数，用于前端展示 */
    public int chunkCount() {
        try {
            return store.count();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 回答一个问题。
     *
     * synchronized：PgVectorStore 内部是单连接，多线程并发会出错。
     * 本地单用户场景够了，真要多用户得换成连接池。
     */
    public synchronized AskResponse ask(String question, int topK) throws Exception {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }

        // ① 向量化（单独计时，便于在前端看清各阶段耗时）
        long t0 = System.currentTimeMillis();
        embedder.embed(question);
        long embedMs = System.currentTimeMillis() - t0;

        // ② 召回 + 精排（精排失败自动降级）
        long t1 = System.currentTimeMillis();
        RetrievalPipeline.Outcome outcome;
        boolean reranked = true;
        try {
            outcome = fullPipeline.retrieveDetailed(question);
        } catch (LlmException e) {
            System.out.println("⚠ 精排不可用，降级为纯召回: " + e.getMessage());
            outcome = fallbackPipeline.retrieveDetailed(question);
            reranked = false;
        }
        long searchMs = outcome.recallMs();
        long rerankMs = outcome.rerankMs();

        List<RetrievalPipeline.Candidate> candidates = outcome.candidates();
        if (candidates.isEmpty()) {
            return new AskResponse(
                    "知识库中还没有内容。请先运行 RagIndexDemo 建立索引。",
                    List.of(), false, reranked, embedMs, searchMs, rerankMs, 0, 0);
        }

        int limit = Math.max(1, Math.min(topK, candidates.size()));

        // ③ 拼上下文
        List<Source> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            RetrievalPipeline.Candidate c = candidates.get(i);
            PgVectorStore.Hit h = c.hit();

            String pages = h.startPage() == h.endPage()
                    ? "P" + h.startPage()
                    : "P" + h.startPage() + "-" + h.endPage();
            String section = (h.section() == null || h.section().isBlank()) ? "（无章节）" : h.section();

            context.append("【资料").append(i + 1).append("】《")
                    .append(h.docId()).append("》 ").append(pages).append(" ").append(section)
                    .append('\n').append(truncate(h.content(), MAX_SNIPPET_CHARS))
                    .append("\n\n");

            sources.add(new Source(h.docId(), section, pages,
                    round(c.rerankScore()), round(c.recallScore()),
                    truncate(h.content(), 160), h.images()));
        }

        // ④ 调模型
        List<Msg> messages = new ArrayList<>(template.toMessages());
        messages.add(Msg.user("【参考资料】\n" + context + "\n【问题】" + question));

        long t2 = System.currentTimeMillis();
        LlmResponse resp;
        try {
            resp = llm.chat(new LlmRequest(null, null, messages, 0.1, 1200));
        } catch (LlmException e) {
            return new AskResponse("模型调用失败：" + e.getMessage(),
                    sources, false, reranked, embedMs, searchMs, rerankMs, 0, 0);
        }
        long llmMs = System.currentTimeMillis() - t2;

        String answer = resp.text() == null ? "" : resp.text().strip();
        boolean answered = !answer.isBlank() && !answer.contains("资料中未提及");

        if (answer.isBlank()) {
            answer = "模型没有返回内容，请换个问法重试。";
        }

        return new AskResponse(answer, sources, answered, reranked,
                embedMs, searchMs, rerankMs, llmMs, resp.totalTokens());
    }

    private String truncate(String s, int n) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    @Override
    public void close() throws Exception {
        store.close();
    }
}
