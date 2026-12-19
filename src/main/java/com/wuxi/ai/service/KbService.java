package com.wuxi.ai.service;

import com.wuxi.ai.model.Chunk;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.Chunker;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.Embedder;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.ImageExtractor;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.OpenAiCompatibleEmbedder;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.PdfLoader;
import org.springframework.stereotype.Service;
import com.wuxi.ai.repository.PgVectorStore;
import org.springframework.stereotype.Service;
import com.wuxi.ai.model.SourceDocument;
import org.springframework.stereotype.Service;
import com.wuxi.ai.rag.TableChunkExtractor;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import org.springframework.stereotype.Service;
import java.nio.file.Path;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import org.springframework.stereotype.Service;
import java.util.List;
import org.springframework.stereotype.Service;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 知识库管理：导入 PDF / 列文档 / 删除文档。
 *
 * 导入流程和 RagIndexDemo 一致：
 *   PDF → PdfLoader 解析 → Chunker 切分 → ImageExtractor 抽图
 *       → TableChunkExtractor 表格 chunk → 向量化 → 写 pgvector
 *
 * 上传的 PDF 存到 KB_DIR（默认 data/kb）；图片存到 data/kb/images。
 * 文档 id 取文件名（去掉 .pdf）——和原来的索引一致。
 */
@Service
public final class KbService implements AutoCloseable {

    /** 一次导入的结果 */
    public record ImportResult(String id, String title, int pageCount, int chunks, long tookMs) {
    }

    private final PgVectorStore store;
    private final Embedder embedder;
    private final Path kbDir;
    private final Path imageDir;

    public KbService() throws Exception {
        String dir = System.getenv("KB_DIR");
        this.kbDir = Path.of(dir == null || dir.isBlank() ? "data/kb" : dir);
        this.imageDir = kbDir.resolve("images");
        Files.createDirectories(imageDir);

        this.embedder = OpenAiCompatibleEmbedder.local();
        this.store = PgVectorStore.local();
        this.store.ensureSchema(embedder.dimension());
    }

    public List<PgVectorStore.DocumentInfo> listDocuments() throws Exception {
        return store.listDocuments();
    }

    public boolean deleteDocument(String id) throws Exception {
        return store.deleteDocument(id);
    }

    public int countChunks() throws Exception {
        return store.count();
    }

    /**
     * 保存上传的 PDF 并导入知识库。
     *
     * @param filename 原始文件名（只取最后一段，避免路径穿越）
     * @param bytes    PDF 字节
     */
    public ImportResult importUpload(String filename, byte[] bytes) throws Exception {
        String clean = sanitize(filename);
        if (!clean.toLowerCase().endsWith(".pdf")) {
            throw new IllegalArgumentException("只支持 PDF 文件");
        }
        String docId = clean.substring(0, clean.length() - 4).trim();
        if (docId.isEmpty()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        Path pdf = kbDir.resolve(clean);
        Files.write(pdf, bytes);
        return importPdf(pdf, docId);
    }

    /** 对磁盘上一个 PDF 走一遍完整建索引流程 */
    public ImportResult importPdf(Path pdf, String docId) throws Exception {
        long t0 = System.currentTimeMillis();

        PdfLoader loader = new PdfLoader();
        Chunker chunker = Chunker.defaults();
        ImageExtractor imageExtractor = new ImageExtractor();

        SourceDocument doc = loader.load(pdf, docId);
        Map<Integer, List<String>> images = imageExtractor.extract(pdf, imageDir, docId);
        List<Chunk> chunks = new ArrayList<>(chunker.split(doc, images));

        // 表格单独抽成「一行一个 chunk」，避免被 500 字稀释
        List<Chunk> tableChunks = new TableChunkExtractor().extract(pdf, docId, doc.pages());
        chunks.addAll(tableChunks);

        store.upsertDocument(doc);
        int written = store.insertChunks(chunks, embedder, 16);

        return new ImportResult(docId, doc.title(), doc.pageCount(), written,
                System.currentTimeMillis() - t0);
    }

    /** 只取文件名最后一段 + 去掉非法字符 */
    private static String sanitize(String filename) {
        String s = filename == null ? "" : filename;
        s = s.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.replaceAll("[\\r\\n\\t\\u0000]", "").trim();
        return s;
    }

    @Override
    public void close() throws Exception {
        store.close();
    }
}
