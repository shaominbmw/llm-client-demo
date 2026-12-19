package com.wuxi.ai.service;


import com.wuxi.ai.model.AskResponse;
import org.springframework.stereotype.Service;
import com.wuxi.ai.model.Chunk;
import org.springframework.stereotype.Service;
import com.wuxi.ai.model.Source;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmClient;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmClientRegistry;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmConfig;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmException;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmRequest;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.LlmResponse;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.Msg;
import org.springframework.stereotype.Service;
import com.wuxi.ai.llm.PromptTemplate;
import org.springframework.stereotype.Service;
import com.wuxi.ai.obs.LangfuseTracer;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.Embedder;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.SemanticCache;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.HttpReranker;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.HybridSearcher;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.OpenAiCompatibleEmbedder;
import org.springframework.stereotype.Service;
import com.wuxi.ai.repository.PgVectorStore;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.Reranker;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.RetrievalPipeline;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import org.springframework.stereotype.Service;
import java.util.LinkedHashSet;
import org.springframework.stereotype.Service;
import java.util.List;
import org.springframework.stereotype.Service;
import java.util.Set;
import org.springframework.stereotype.Service;
import java.util.regex.Matcher;
import org.springframework.stereotype.Service;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * RAG 业务逻辑：检索 + 生成 + 拒答 + 引用校验。
 *
 * ── 检索（两阶段，实测最优）──
 *   问题 → 向量召回 10 条 → 精排挑 5 条 → 拼上下文 → 调大模型 → 答案 + 引用
 *
 * ── 拒答有两道防线（缺一不可）──
 *
 *   第一道：分数阈值（模型调用之前）
 *     精排最高分 < 0.2 时直接拒答，不调模型。
 *     实测：天气/红烧肉/Java GC 这类问题最高分在 0.0006~0.10，稳落在阈值下。
 *     好处：省钱、快、而且不会编。
 *
 *   第二道：prompt 约束（模型调用时）
 *     阈值挡不住"语义近似但实体错"的问题。实测两个漏网的：
 *       「埃夫特公司的股票代码是多少」→ 0.9413
 *         因为表格里有「滤波板组件 | 10910007750」，零件号长得像股票代码
 *       「库卡机器人的防护等级是多少」→ 0.4380
 *         因为语料里确有「防护等级 IP65/IP54」，只是不是库卡的
 *     这两个只能靠模型自己判断"资料讲的是埃夫特，不是库卡"。
 *
 *   ⚠️ 所以不能说"有了阈值就不需要 prompt 约束"，两者管的是不同的事。
 *
 * ── 引用校验 ──
 *   模型可能引用不存在的编号（[7] 但只有 5 条资料），
 *   或者声称"依据：[1]"却根本没引用。这里做一次结构校验并给出告警。
 */
@Service
public final class RagService implements AutoCloseable {

    /** 每段参考资料最多塞多少字，控制 token 消耗 */
    private static final int MAX_SNIPPET_CHARS = 600;

    /** 精排候选池大小（实测最优） */
    private static final int RECALL_N = 10;

    /** 最终给模型的资料条数 */
    private static final int TOP_K = 5;

    /**
     * 拒答阈值（精排最高分）。
     *
     * 实测依据（465 chunk 语料，10 个问题）：
     *   明显无关：0.0006（Java GC）/ 0.0067（价格）/ 0.061（红烧肉）/ 0.104（天气）
     *   擦边相关：0.186（问"润滑脂更换周期"——手册有润滑脂内容但没有周期）
     *   明确相关：0.438 / 0.464 / 0.909 / 0.994
     *
     * 取 0.15：挡住"明显无关"，放过"擦边相关"（后者应让模型解释"资料只提到步骤，没提周期"）。
     * 第一版取 0.2，把 0.186 那条误拒了——阈值高一档，就会伤到正常问题。
     *
     * ⚠️ 样本只有 10 题，语料或问题类型一变必须重新标定。
     *    0.104 与 0.15 之间只差 0.046，边距很薄。
     */
    private static final double REFUSE_THRESHOLD = 0.15;

    /** high / medium 的分界 */
    private static final double HIGH_CONFIDENCE = 0.7;

    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)]");

    private final Embedder embedder;
    private final PgVectorStore store;
    private final LlmClient llm;
    private final PromptTemplate template;

    private final RetrievalPipeline fullPipeline;
    private final RetrievalPipeline fallbackPipeline;

    /** 可观测性：没配 LANGFUSE_* 环境变量时为 null（不埋点） */
    private final LangfuseTracer tracer;

    /** 4.5 语义缓存（默认开；RAG_CACHE_ENABLED=false 可关） */
    private final SemanticCache cache;

    /** 4.5 模型分级路由：高置信走便宜模型，低置信走强模型（RAG_ROUTING=off 可关） */
    private final boolean routing;
    private final String cheapModel;
    private final String strongModel;

    /**
     * 最近一次 ask() 拼出来的完整上下文（就是喂给模型的【参考资料】原文）。
     * 供评测用——AskResponse.sources 里的 snippet 只有 160 字，判忠实度不够。
     * 不是线程安全的：评测是单线程跑，ask() 本身也是 synchronized。
     */
    private String lastContext = "";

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

        // 观测是可选的：没配 key 就是 null，不影响主流程
        this.tracer = LangfuseTracer.fromEnv();

        // 4.5 成本优化（都可用环境变量关掉）
        // 阈值 0.99：实测 0.95 会把「上方留多少空间」和「两侧留多少空间」（相似度 0.9504）误判成同题——
        // 宁可只命中标点/大小写/空格的微差，也不能串题。依据见 SemanticCache 注释。
        boolean cacheEnabled = !"false".equalsIgnoreCase(env("RAG_CACHE_ENABLED", "true"));
        this.cache = cacheEnabled
                ? new SemanticCache(Double.parseDouble(env("RAG_CACHE_THRESHOLD", "0.99")),
                                    Integer.parseInt(env("RAG_CACHE_SIZE", "200")))
                : null;
        // 4.5 模型分级路由：**默认关闭**。
        // 实测：按 topScore 把低置信题路由到 deepseek-v4-pro（推理模型）后，4.3 回归抓到了
        // 回归——faithfulness 0.999 → 0.967。原因是思考过程也占 maxTokens：预算 1200 时
        // 4 道题的答案只剩思考、正文被截断；调到 4000 后恢复 3 道，EC3-P08 仍截断。
        // 要开启：RAG_ROUTING=on，同时调 RAG_STRONG_MAX_TOKENS，并先跑一遍回归。
        this.routing = !"off".equalsIgnoreCase(env("RAG_ROUTING", "off"));
        this.cheapModel = env("RAG_MODEL_CHEAP", "deepseek-flash");
        this.strongModel = env("RAG_MODEL_STRONG", "deepseek-v4-pro");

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
                        "注意核对问题里的具体型号/品牌是否和资料一致；"
                                + "问的是别的品牌或型号时，回答「资料中未提及」",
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

    /** 最近一次 ask() 喂给模型的完整【参考资料】原文（评测用） */
    public synchronized String lastContext() {
        return lastContext;
    }

    public int chunkCount() {
        try {
            return store.count();
        } catch (Exception e) {
            return 0;
        }
    }

    public synchronized AskResponse ask(String question, int topK) throws Exception {
        this.lastContext = "";
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }

        // ① 向量化
        long t0 = System.currentTimeMillis();
        float[] queryVector = embedder.embed(question);
        long embedMs = System.currentTimeMillis() - t0;

        // ①.5 语义缓存（4.5）：问过/几乎一样的直接返回，省掉召回+精排+模型
        //     阈值 0.95 的来由见 SemanticCache 注释（J1 vs J2 相似度 0.9137，绝不能当同题）
        if (cache != null) {
            var hit = cache.find(queryVector);
            if (hit.isPresent()) {
                AskResponse cached = hit.get().response();
                AskResponse result = new AskResponse(cached.answer(), cached.sources(), cached.answered(),
                        cached.refused(), cached.confidence(), cached.topScore(), cached.warning(),
                        cached.reranked(), embedMs, 0, 0, 0, 0, true, cached.model());
                trace(question, result, null, 0, 0, "");
                return result;
            }
        }

        // ② 召回 + 精排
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
            AskResponse empty = new AskResponse(
                    "知识库中还没有内容。请先运行 RagIndexDemo 建立索引。",
                    List.of(), false, true, "none", 0, null, reranked,
                    embedMs, searchMs, rerankMs, 0, 0, false, null);
            trace(question, empty, null, 0, 0, "");
            return empty;
        }

        int limit = Math.max(1, Math.min(topK, candidates.size()));
        double topScore = candidates.get(0).rerankScore();
        String confidence = confidenceOf(topScore);

        // ③ 第一道防线：分数过低，直接拒答（不调模型）
        //    注意：降级模式（没走精排）下 topScore 恒为 0，不能用阈值判断。
        if (reranked && topScore < REFUSE_THRESHOLD) {
            AskResponse result = new AskResponse(
                    "知识库中没有找到与这个问题相关的内容。\n"
                            + "我目前只掌握埃夫特机器人的使用维护手册，无法回答这类问题。",
                    List.of(), false, true, "none", round(topScore), null, reranked,
                    embedMs, searchMs, rerankMs, 0, 0, false, null);
            trace(question, result, null, 0, 0, "");
            return result;
        }

        // ④ 拼上下文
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
        this.lastContext = context.toString();

        // ⑤ 调模型
        List<Msg> messages = new ArrayList<>(template.toMessages());
        messages.add(Msg.user("【参考资料】\n" + context + "\n【问题】" + question));

        long t2 = System.currentTimeMillis();
        // 4.5 模型分级路由：高置信（topScore >= 0.7）走便宜模型，低置信走强模型
        String model = routing ? (topScore >= HIGH_CONFIDENCE ? cheapModel : strongModel) : null;
        // ⚠️ 强模型（deepseek-v4-pro）是推理模型：思考过程也占 maxTokens。
        //    预算还按 1200 时，4 道低置信题只剩下思考、正文被截断——4.3 回归当场抓到
        //    （faithfulness 0.999 → 0.967）。所以强模型单独给更大的预算。
        int maxTokens = (routing && topScore < HIGH_CONFIDENCE)
                ? Integer.parseInt(env("RAG_STRONG_MAX_TOKENS", "4000"))
                : 1200;
        LlmResponse resp;
        try {
            resp = llm.chat(new LlmRequest(null, model, messages, 0.1, maxTokens));
        } catch (LlmException e) {
            AskResponse failed = new AskResponse("模型调用失败：" + e.getMessage(),
                    sources, false, false, confidence, round(topScore), null, reranked,
                    embedMs, searchMs, rerankMs, 0, 0, false, null);
            trace(question, failed, null, 0, 0, context.toString());
            return failed;
        }
        long llmMs = System.currentTimeMillis() - t2;

        String answer = resp.text() == null ? "" : resp.text().strip();
        if (answer.isBlank()) {
            answer = "模型没有返回内容，请换个问法重试。";
        }

        // 判断"是否真的答了"。
        // 不能简单用 answer.contains("资料中未提及")——模型经常会说
        // "资料中未提及「本体」这一表述；若指 ER50-2700，其防护等级为 IP65/IP54"，
        // 这是有价值的回答，不该判成未答。
        // 只有"纯拒答"（几乎只有那句拒绝、没有补充内容）才算未答。
        boolean answered = !isPureRefusal(answer);

        // ⑥ 引用校验
        String warning = validateCitations(answer, sources.size());

        AskResponse result = new AskResponse(answer, sources, answered, false, confidence,
                round(topScore), warning, reranked,
                embedMs, searchMs, rerankMs, llmMs, resp.totalTokens(), false, resp.model());
        if (cache != null) {
            cache.put(question, queryVector, result);
        }
        trace(question, result, resp.model(), resp.promptTokens(), resp.completionTokens(), context.toString());
        return result;
    }

    private static String env(String name, String defaultValue) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? defaultValue : v;
    }

    private void trace(String question, AskResponse result, String model,
                       int promptTokens, int completionTokens, String context) {
        if (tracer != null) {
            tracer.traceRag(question, result, model, promptTokens, completionTokens, context);
        }
    }

    /**
     * 是否是"纯拒答"：整段基本只有一句"资料中未提及"，没有补充信息。
     *
     * 判据：含"未提及" 且 去掉引用标注和"依据"行之后少于 40 字。
     */
    private boolean isPureRefusal(String answer) {
        if (!answer.contains("未提及")) {
            return false;
        }
        String body = answer
                .replaceAll("依据[:：].*$", "")
                .replaceAll("\\[\\d+]", "")
                .replaceAll("\\s+", "")
                .strip();
        return body.length() < 40;
    }

    /**
     * 引用校验：模型可能引用不存在的编号，或者引用了却对不上。
     *
     * 这是"轻校验"——只查结构（编号是否越界），不查内容是否真的支撑结论
     * （那需要再调一次模型判断，成本翻倍，等有明确需求再说）。
     */
    private String validateCitations(String answer, int sourceCount) {
        Set<Integer> cited = new LinkedHashSet<>();
        Matcher m = CITATION.matcher(answer);
        while (m.find()) {
            cited.add(Integer.parseInt(m.group(1)));
        }

        if (cited.isEmpty()) {
            return "答案没有标注引用编号，无法核对出处";
        }

        List<Integer> outOfRange = cited.stream().filter(i -> i < 1 || i > sourceCount).toList();
        if (!outOfRange.isEmpty()) {
            return "答案引用了不存在的资料编号 " + outOfRange + "（共 " + sourceCount + " 条资料）";
        }
        return null;
    }

    private String confidenceOf(double topScore) {
        if (topScore >= HIGH_CONFIDENCE) {
            return "high";
        }
        return topScore >= REFUSE_THRESHOLD ? "medium" : "low";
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
