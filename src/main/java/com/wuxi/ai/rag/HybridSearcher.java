package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.repository.PgVectorStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 混合检索：向量（语义）+ 关键词（字面）双路召回，用加权 RRF 融合。
 *
 * ── 为什么必须两条路 ──
 *   「E0012 是什么报警」→ 纯向量会漏，因为 "E0012" 在语义空间里没有重量
 *   「动作范围多大」    → 纯关键词会漏，因为手册写的是「允许范围」
 *
 * ── 为什么不能简单相加（第一版踩过的坑）──
 *   第一版用「命中次数 × 10 + 模糊分」做关键词分，然后等权 RRF。
 *   结果混合检索反而比纯向量更差：
 *     「J1」出现在 40+ 个 chunk 里，命中它毫无区分度，
 *     但它给这些 chunk 都加了分，把真正的答案挤下去了。
 *
 * ── 修正：按 IDF 加权 ──
 *   token 的区分能力 = 稀有度。只保留稀有 token，权重 = 1/df：
 *     df = 3   → 权重 0.33（"M12x25"，几乎能锁定答案）
 *     df = 40  → 直接丢弃（"J1"，到处都是）
 *
 * ── 为什么用 RRF 而不是加权求和 ──
 *   两路分数不可比：向量是余弦相似度（0~1），关键词是加权命中分（0~N）。
 *   RRF 只看排名，天然免疫量纲问题：
 *
 *     score(doc) = w_vec/(k+rank_vec) + w_kw/(k+rank_kw)      k = 60
 *
 * ── 一条重要经验 ──
 *   混合检索不是"加上就一定变好"。关键词路做粗糙了会拖累向量路。
 *   必须用评测集对比，而不是凭感觉判断。
 */
public final class HybridSearcher {

    /** RRF 的平滑常数，60 是论文推荐值 */
    private static final int RRF_K = 60;

    /**
     * 硬 token：型号、代码、编号。
     * 例：E0012、M12X25、ER50-2700、J1、24V、IP65、LOCTITE577
     */
    private static final Pattern HARD_TOKEN =
            Pattern.compile("[A-Za-z][A-Za-z0-9\\-]{1,}|[0-9]+[A-Za-z][A-Za-z0-9\\-]*");

    /** 单路召回的候选数，要比最终 topK 大，融合才有意义 */
    private static final int DEFAULT_RECALL = 20;

    /**
     * token 出现在超过这个比例的 chunk 里，就认为它没区分度，丢弃。
     *
     * 0.03 是实测定出来的：212 个 chunk 里，门槛约等于 6。
     *   M12x25 (df=2)   → 保留
     *   IP65   (df=1)   → 保留
     *   J1     (df=12)  → 丢弃（到处都是，命中它说明不了什么）
     *   ER50-2700(df=12)→ 丢弃（同上）
     */
    private static final double MAX_DF_RATIO = 0.03;

    /**
     * 融合后的结果。
     *
     * @param hit     命中的 chunk
     * @param rrf     RRF 融合得分
     * @param vecRank 在向量路的排名（0 表示没被向量路召回）
     * @param kwRank  在关键词路的排名（0 表示没被关键词路召回）
     */
    public record Result(PgVectorStore.Hit hit, double rrf, int vecRank, int kwRank) {

        public String route() {
            if (vecRank > 0 && kwRank > 0) {
                return "向量+关键词";
            }
            return vecRank > 0 ? "仅向量" : "仅关键词";
        }

        /** 展示用的相似度：向量分数，没被向量召回就显示 0 */
        public double similarity() {
            return vecRank > 0 ? hit.score() : 0;
        }
    }

    /** 一个 token 的处理决策，用于调试和解释 */
    public record TokenInfo(String token, int df, double weight, boolean used) {
        public String reason() {
            if (df == 0) {
                return "库中没有，关键词路无法贡献";
            }
            return used ? "采用（稀有）" : "丢弃（太常见）";
        }
    }

    /** 一次检索的完整结果，含 token 决策 */
    public record Outcome(List<Result> results, List<TokenInfo> tokens, int corpusSize) {
    }

    private final PgVectorStore store;
    private final Embedder embedder;

    /** 向量路权重 */
    private double vectorWeight = 1.0;
    /** 关键词路权重 */
    private double keywordWeight = 1.0;

    public HybridSearcher(PgVectorStore store, Embedder embedder) {
        this.store = store;
        this.embedder = embedder;
    }

    /** 调节两路权重，用于评测时对比 */
    public HybridSearcher weights(double vectorWeight, double keywordWeight) {
        this.vectorWeight = vectorWeight;
        this.keywordWeight = keywordWeight;
        return this;
    }

    public List<Result> search(String question, int topK) throws Exception {
        return searchDetailed(question, topK, DEFAULT_RECALL).results();
    }

    public Outcome searchDetailed(String question, int topK, int recall) throws Exception {
        // ① 向量路
        float[] qv = embedder.embed(question);
        List<PgVectorStore.Hit> vecHits = store.search(qv, recall);

        // ② 关键词路：先算 IDF，只留稀有 token
        int corpusSize = store.count();
        List<String> rawTokens = extractTokens(question);
        List<TokenInfo> tokenInfos = new ArrayList<>();
        List<String> usefulTokens = new ArrayList<>();
        List<Double> weights = new ArrayList<>();

        int maxDf = Math.max(3, (int) Math.ceil(corpusSize * MAX_DF_RATIO));
        for (String t : rawTokens) {
            int df = store.documentFrequency(t);
            boolean used = df > 0 && df <= maxDf;
            // 权重 = 1/df，越稀有越高；未采用的 token 权重记 0
            double w = used ? 1.0 / df : 0;
            tokenInfos.add(new TokenInfo(t, df, w, used));
            if (used) {
                usefulTokens.add(t);
                weights.add(w);
            }
        }

        List<PgVectorStore.Hit> kwHits = usefulTokens.isEmpty()
                ? List.of()
                : store.tokenSearch(usefulTokens, weights, recall);

        // 同分检测：如果关键词路前几名分数完全一样，说明它区分不了候选，
        // 那个"排名"只是数据库的物理顺序，是噪音。
        // 这时候必须整条丢弃，否则 RRF 会把噪音当成"第 1 名"放大。
        if (isTie(kwHits)) {
            kwHits = List.of();
        }

        // ③ 加权 RRF 融合
        List<Result> merged = rrfMerge(vecHits, kwHits, topK);
        return new Outcome(merged, tokenInfos, corpusSize);
    }

    /** 前几名的关键词分数是否完全相同（= 无法区分） */
    private boolean isTie(List<PgVectorStore.Hit> hits) {
        if (hits.size() < 2) {
            return false;
        }
        int check = Math.min(5, hits.size());
        double first = hits.get(0).score();
        for (int i = 1; i < check; i++) {
            if (Math.abs(hits.get(i).score() - first) > 1e-9) {
                return false;
            }
        }
        // 前 5 名全同分 → 这是假排名
        return true;
    }

    /**
     * 从问题里抽出"必须字面命中"的 token。
     *
     * 只抽英数混合的：中文不切词，交给向量路处理——
     * 硬切中文会把「动作范围」切成「动作」「范围」，反而引入噪音。
     */
    public static List<String> extractTokens(String question) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = HARD_TOKEN.matcher(question);
        while (m.find()) {
            String t = m.group().strip();
            if (t.length() >= 2) {
                out.add(t);
            }
        }
        return List.copyOf(out);
    }

    private List<Result> rrfMerge(List<PgVectorStore.Hit> vecHits,
                                  List<PgVectorStore.Hit> kwHits,
                                  int topK) {
        Map<String, double[]> scores = new LinkedHashMap<>();   // id -> {rrf, vecRank, kwRank}
        Map<String, PgVectorStore.Hit> byId = new LinkedHashMap<>();

        for (int i = 0; i < vecHits.size(); i++) {
            PgVectorStore.Hit h = vecHits.get(i);
            byId.put(h.id(), h);
            double[] s = scores.computeIfAbsent(h.id(), k -> new double[3]);
            s[0] += vectorWeight / (RRF_K + i + 1);
            s[1] = i + 1;
        }

        for (int i = 0; i < kwHits.size(); i++) {
            PgVectorStore.Hit h = kwHits.get(i);
            // 用 putIfAbsent：同一个 chunk 两路都被召回时，必须保留【向量路】的 Hit。
            // 关键词路的 Hit.score 是加权命中分（可能 >1），不是余弦相似度——
            // 覆盖会导致展示的"相似度"变成 1.000 这种假数字。
            byId.putIfAbsent(h.id(), h);
            double[] s = scores.computeIfAbsent(h.id(), k -> new double[3]);
            s[0] += keywordWeight / (RRF_K + i + 1);
            s[2] = i + 1;
        }

        List<Result> results = new ArrayList<>();
        for (Map.Entry<String, double[]> e : scores.entrySet()) {
            double[] s = e.getValue();
            results.add(new Result(byId.get(e.getKey()), s[0], (int) s[1], (int) s[2]));
        }
        results.sort((a, b) -> Double.compare(b.rrf(), a.rrf()));
        return results.size() <= topK ? results : new ArrayList<>(results.subList(0, topK));
    }
}
