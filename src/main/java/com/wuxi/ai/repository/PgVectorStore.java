package com.wuxi.ai.repository;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.model.SourceDocument;
import com.wuxi.ai.rag.Embedder;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * pgvector 存储层。
 *
 * 为什么用 pgvector 而不是专用向量数据库（Milvus / Qdrant）：
 *   - 向量和业务数据（文档、权限、日志）可以放在同一个库，不用做数据同步
 *   - 就是标准 PostgreSQL，SQL 通用，运维成本低
 *   - 十万级向量毫无压力，工厂场景完全够用
 *
 * 关键 SQL 知识点：
 *   embedding 列的类型是 vector(1024)，插入时要显式转换：?::vector
 *   相似度用余弦距离运算符 <=>，score = 1 - distance
 */
public final class PgVectorStore implements AutoCloseable {

    /** 检索命中结果 */
    public record Hit(
            String id,
            String docId,
            int seq,
            String section,
            int startPage,
            int endPage,
            String content,
            List<String> images,
            double score
    ) {
    }

    /** 知识库里的一个文档（给前端知识库管理用） */
    public record DocumentInfo(
            String id,
            String title,
            int pageCount,
            int chunkCount,
            String createdAt
    ) {
    }

    private final Connection conn;

    public PgVectorStore(String jdbcUrl, String user, String password) throws SQLException {
        this.conn = DriverManager.getConnection(jdbcUrl, user, password);
        this.conn.setAutoCommit(false);
    }

    /** 本机 Docker 里的 pgvector（端口 5433）；容器里用 PG_URL/PG_USER/PG_PASSWORD */
    public static PgVectorStore local() throws SQLException {
        return new PgVectorStore(
                env("PG_URL", "jdbc:postgresql://127.0.0.1:5433/ragdb"),
                env("PG_USER", "postgres"),
                env("PG_PASSWORD", "postgres"));
    }

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }

    /**
     * 建表 + 建索引。可重复执行。
     *
     * @param dim 向量维度，必须和 embedding 模型一致（bge-m3 = 1024）
     */
    public void ensureSchema(int dim) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS vector");
            // pg_trgm：三元组模糊匹配，让中文/英文都能做"近似词"检索
            st.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS documents (
                      id          TEXT PRIMARY KEY,
                      title       TEXT NOT NULL,
                      path        TEXT,
                      page_count  INT,
                      created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """);

            st.execute("""
                    CREATE TABLE IF NOT EXISTS chunks (
                      id          TEXT PRIMARY KEY,
                      doc_id      TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
                      seq         INT NOT NULL,
                      section     TEXT,
                      start_page  INT,
                      end_page    INT,
                      content     TEXT NOT NULL,
                      embedding   vector(%d),
                      images      JSONB,
                      model       TEXT,
                      created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
                    )
                    """.formatted(dim));

            st.execute("CREATE INDEX IF NOT EXISTS idx_chunks_doc ON chunks(doc_id)");

            // HNSW：近似最近邻索引，查询复杂度从全表扫描降到对数级
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_chunks_embedding
                      ON chunks USING hnsw (embedding vector_cosine_ops)
                    """);

            // 关键词检索用的三元组索引
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_chunks_content_trgm
                      ON chunks USING gin (content gin_trgm_ops)
                    """);
        }
        conn.commit();
    }

    /** 写入/更新文档元信息 */
    public void upsertDocument(SourceDocument doc) throws SQLException {
        String sql = """
                INSERT INTO documents (id, title, path, page_count)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET
                  title = EXCLUDED.title,
                  path = EXCLUDED.path,
                  page_count = EXCLUDED.page_count
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, doc.id());
            ps.setString(2, doc.title());
            ps.setString(3, doc.path());
            ps.setInt(4, doc.pageCount());
            ps.executeUpdate();
        }
        conn.commit();
    }

    /**
     * 批量写入 chunk（自动算向量）。
     *
     * @return 成功写入条数
     */
    public int insertChunks(List<Chunk> chunks, Embedder embedder, int batchSize) throws SQLException {
        if (chunks.isEmpty()) {
            return 0;
        }
        // 先清掉这些文档的旧 chunk，避免重复入库
        List<String> docIds = chunks.stream().map(Chunk::docId).distinct().toList();
        for (String docId : docIds) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM chunks WHERE doc_id = ?")) {
                ps.setString(1, docId);
                ps.executeUpdate();
            }
        }

        String sql = """
                INSERT INTO chunks
                  (id, doc_id, seq, section, start_page, end_page, content, embedding, images, model)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::vector, ?::jsonb, ?)
                """;

        int written = 0;
        for (int from = 0; from < chunks.size(); from += batchSize) {
            List<Chunk> slice = chunks.subList(from, Math.min(from + batchSize, chunks.size()));
            List<String> texts = slice.stream().map(Chunk::text).toList();
            List<float[]> vectors = embedder.embedBatch(texts);

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < slice.size(); i++) {
                    Chunk c = slice.get(i);
                    ps.setString(1, c.id());
                    ps.setString(2, c.docId());
                    ps.setInt(3, c.seq());
                    ps.setString(4, c.section());
                    ps.setInt(5, c.startPage());
                    ps.setInt(6, c.endPage());
                    ps.setString(7, c.text());
                    ps.setString(8, toVectorLiteral(vectors.get(i)));
                    ps.setString(9, toJsonArray(c.images()));
                    ps.setString(10, embedder.modelName());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
            written += slice.size();
            System.out.printf("   已写入 %d / %d%n", written, chunks.size());
        }
        return written;
    }

    /** 语义检索 */
    public List<Hit> search(float[] queryVector, int topK) throws SQLException {
        String sql = """
                SELECT id, doc_id, seq, section, start_page, end_page, content, images,
                       1 - (embedding <=> ?::vector) AS score
                FROM chunks
                ORDER BY embedding <=> ?::vector
                LIMIT ?
                """;
        String vec = toVectorLiteral(queryVector);
        List<Hit> hits = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, vec);
            ps.setString(2, vec);
            ps.setInt(3, topK);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    hits.add(new Hit(
                            rs.getString("id"),
                            rs.getString("doc_id"),
                            rs.getInt("seq"),
                            rs.getString("section"),
                            rs.getInt("start_page"),
                            rs.getInt("end_page"),
                            rs.getString("content"),
                            parseJsonArray(rs.getString("images")),
                            rs.getDouble("score")));
                }
            }
        }
        return hits;
    }

    /**
     * 统计 token 在多少 chunk 里出现过（document frequency）。
     *
     * 为什么要这个：token 的"稀有度"决定它的区分能力。
     *   "J1"       出现在 40+ 个 chunk  → 命中它说明不了什么，权重应该很低
     *   "M12x25"   只出现在 3 个 chunk  → 命中它几乎可以锁定答案，权重应该很高
     * 这正是 BM25 里 IDF 的思想：越少见的词，信息量越大。
     */
    public int documentFrequency(String token) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT count(*) FROM chunks WHERE content ILIKE ?")) {
            ps.setString(1, "%" + token + "%");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /**
     * 关键词检索：按 token 命中的加权和排序。
     *
     * @param tokens  已过滤过的硬 token（稀有、有区分度）
     * @param weights 与 tokens 一一对应的权重（通常 = 1/df）
     */
    public List<Hit> tokenSearch(List<String> tokens, List<Double> weights, int limit) throws SQLException {
        if (tokens == null || tokens.isEmpty()) {
            return List.of();
        }
        if (tokens.size() != weights.size()) {
            throw new IllegalArgumentException("tokens 与 weights 数量必须一致");
        }

        StringBuilder sql = new StringBuilder("""
                SELECT id, doc_id, seq, section, start_page, end_page, content, images,
                """);
        sql.append("(");
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                sql.append(" + ");
            }
            sql.append("CASE WHEN content ILIKE ? THEN ? ELSE 0 END");
        }
        sql.append(") AS kw_score FROM chunks WHERE (");
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                sql.append(" OR ");
            }
            sql.append("content ILIKE ?");
        }
        sql.append(") ORDER BY kw_score DESC LIMIT ?");

        List<Hit> hits = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int p = 1;
            for (int i = 0; i < tokens.size(); i++) {
                ps.setString(p++, "%" + tokens.get(i) + "%");
                ps.setDouble(p++, weights.get(i));
            }
            for (String t : tokens) {
                ps.setString(p++, "%" + t + "%");
            }
            ps.setInt(p, limit);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    hits.add(new Hit(
                            rs.getString("id"),
                            rs.getString("doc_id"),
                            rs.getInt("seq"),
                            rs.getString("section"),
                            rs.getInt("start_page"),
                            rs.getInt("end_page"),
                            rs.getString("content"),
                            parseJsonArray(rs.getString("images")),
                            rs.getDouble("kw_score")));
                }
            }
        }
        return hits;
    }

    public int count() throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM chunks")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** 彻底清空（调试用） */
    public void truncate() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("TRUNCATE chunks, documents CASCADE");
        }
        conn.commit();
    }

    /** 知识库文档列表（含 chunk 数），按导入时间倒序 */
    public List<DocumentInfo> listDocuments() throws SQLException {
        String sql = """
                SELECT d.id, d.title, COALESCE(d.page_count, 0), COUNT(c.id), d.created_at
                FROM documents d LEFT JOIN chunks c ON c.doc_id = d.id
                GROUP BY d.id, d.title, d.page_count, d.created_at
                ORDER BY d.created_at DESC
                """;
        List<DocumentInfo> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new DocumentInfo(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getInt(3),
                        rs.getInt(4),
                        rs.getTimestamp(5).toInstant().toString()));
            }
        }
        return out;
    }

    /** 删除文档；chunks 由外键 ON DELETE CASCADE 一起删掉 */
    public boolean deleteDocument(String docId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM documents WHERE id = ?")) {
            ps.setString(1, docId);
            int n = ps.executeUpdate();
            conn.commit();
            return n > 0;
        }
    }

    private String toVectorLiteral(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10).append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }

    private String toJsonArray(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(items.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    private List<String> parseJsonArray(String json) {
        if (json == null || json.isBlank() || "[]".equals(json)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        String s = json.trim();
        s = s.substring(1, s.length() - 1);
        // 注意：PostgreSQL 的 jsonb 会在逗号后补空格（["a", "b"]），
        // 所以分隔正则必须允许空白，否则整串会被当成一个元素。
        for (String part : s.split(",\\s*(?=\")")) {
            String v = part.trim();
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
                out.add(v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\"));
            }
        }
        return out;
    }

    @Override
    public void close() throws SQLException {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }
}
