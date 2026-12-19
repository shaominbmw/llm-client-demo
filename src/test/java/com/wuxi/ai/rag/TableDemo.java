package com.wuxi.ai.rag;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.TextPosition;

import java.nio.file.Path;
import java.util.List;

/**
 * 表格重建演示：看某一页被还原成什么样。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.TableDemo -Dexec.args="16"
 */
public final class TableDemo {

    private static final Path PDF = Path.of("doc/samples/01-ER50-2700-机械使用维护手册.pdf");

    public static void main(String[] args) throws Exception {
        int pageNo = args.length > 0 ? Integer.parseInt(args[0]) : 16;

        try (PDDocument doc = Loader.loadPDF(PDF.toFile())) {
            PositionedStripper stripper = new PositionedStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(doc.getNumberOfPages());
            stripper.getText(doc);

            List<List<TextPosition>> pages = stripper.pages();
            System.out.println("解析 " + pages.size() + " 页");
            System.out.println();

            List<TextPosition> positions = pages.get(pageNo - 1);
            System.out.println("==== 第 " + pageNo + " 页，字符数 " + positions.size() + " ====");
            System.out.println();

            TableReconstructor recon = new TableReconstructor();
            TableReconstructor.PageLayout layout = recon.layout(positions);

            System.out.println("识别表格: " + layout.tableCount() + " 个，表格行 " + layout.tableRowCount());
            System.out.println("─".repeat(70));
            System.out.println(layout.text());

            // 调试：打印原始行（未过滤垃圾），看 "2.6" 到底在哪
            System.out.println();
            System.out.println("==== 调试：原始行（含垃圾）中包含 '性能' 或 '2' 的 ====");
            int idx = 0;
            for (TableReconstructor.Row row : recon.toRows(positions)) {
                String t = row.flatText();
                if (t.contains("性能") || t.trim().equals("2.6") || t.contains("2.6")) {
                    StringBuilder cells = new StringBuilder();
                    for (TableReconstructor.Cell cell : row.cells()) {
                        cells.append(String.format("@%.0f:[%s] ", cell.x(), cell.text()));
                    }
                    System.out.printf("  #%d y=%.0f  %s%n", ++idx, row.y(), cells);
                }
            }
        }
    }

    private TableDemo() {
    }
}
