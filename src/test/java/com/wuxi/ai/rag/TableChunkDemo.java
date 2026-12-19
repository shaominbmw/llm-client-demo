package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.model.SourceDocument;
import java.nio.file.Path;
import java.util.List;

/**
 * 表格 chunk 抽取演示：看抽出来的 chunk 长什么样。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.TableChunkDemo
 */
public final class TableChunkDemo {

    private static final Path PDF = Path.of("doc/samples/01-ER50-2700-机械使用维护手册.pdf");
    private static final String DOC_ID = "01-ER50-2700-机械使用维护手册";

    public static void main(String[] args) throws Exception {
        PdfLoader loader = new PdfLoader();
        SourceDocument doc = loader.load(PDF, DOC_ID);

        TableChunkExtractor extractor = new TableChunkExtractor();
        List<Chunk> chunks = extractor.extract(PDF, DOC_ID, doc.pages());

        System.out.println("==== 表格 chunk 抽取 ====");
        System.out.println("抽出 " + chunks.size() + " 个表格行 chunk");
        System.out.println();

        System.out.println("前 15 条：");
        chunks.stream().limit(15).forEach(c ->
                System.out.printf("  [%s] %d字  %s%n", c.id(), c.charCount(), shorten(c.text(), 60)));

        System.out.println();
        System.out.println("含「防护等级」的：");
        chunks.stream().filter(c -> c.text().contains("防护等级")).forEach(c ->
                System.out.printf("  %s%n", c.text()));

        System.out.println();
        System.out.println("含「重量」的：");
        chunks.stream().filter(c -> c.text().contains("重量")).forEach(c ->
                System.out.printf("  %s%n", c.text()));

        System.out.println();
        System.out.println("长度分布：");
        System.out.printf("  最短 %d，平均 %.0f，最长 %d%n",
                chunks.stream().mapToInt(Chunk::charCount).min().orElse(0),
                chunks.stream().mapToInt(Chunk::charCount).average().orElse(0),
                chunks.stream().mapToInt(Chunk::charCount).max().orElse(0));
    }

    private static String shorten(String s, int n) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private TableChunkDemo() {
    }
}
