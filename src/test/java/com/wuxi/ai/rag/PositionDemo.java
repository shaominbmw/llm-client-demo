package com.wuxi.ai.rag;


import com.wuxi.ai.model.Page;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 实验：能不能用「字符坐标」还原 PDF 表格结构。
 *
 * 背景：
 *   PDFBox 默认把表格压平成一串文本，参数名和值粘在一起：
 *     "防护等级 IP65(手腕部分)/ IP54(其它部分)重复定位精度 ±0.05mm本体重量 637kg"
 *   结果「防护等级」这条信息被 500 字稀释，向量检索排到第 31 名。
 *
 * 思路：
 *   每个字符在 PDF 里都有 (x, y) 坐标。
 *   同一行的字符 y 相同；同一列的字符 x 相近。
 *   按 y 聚成行、按 x 间隔切列，就能还原表格。
 *
 * 本程序只做诊断，不产出最终结果：看坐标是否规整，决定要不要走这条路。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.rag.PositionDemo -Dexec.args="12"
 */
public final class PositionDemo {

    private static final Path PDF =
            Path.of("doc/samples/01-ER50-2700-机械使用维护手册.pdf");

    public static void main(String[] args) throws Exception {
        int pageNo = args.length > 0 ? Integer.parseInt(args[0]) : 12;

        try (PDDocument doc = Loader.loadPDF(PDF.toFile())) {
            PDPage page = doc.getPage(pageNo - 1);

            PositionStripper stripper = new PositionStripper();
            stripper.setStartPage(pageNo);
            stripper.setEndPage(pageNo);
            stripper.setSortByPosition(false);
            stripper.getText(doc);

            List<TextPosition> all = stripper.positions;
            System.out.println("==== 第 " + pageNo + " 页，共 " + all.size() + " 个字符 ====");

            // 只保留水平文字（dir == 0）。旋转水印的 dir 不是 0，会被整体剔除。
            List<TextPosition> horizontal = all.stream()
                    .filter(tp -> Math.abs(tp.getDir()) < 0.5f)
                    .toList();
            System.out.println("水平字符: " + horizontal.size() + "（过滤掉旋转水印 "
                    + (all.size() - horizontal.size()) + " 个）");
            System.out.println();

            // 按 y 聚成"视觉行"（容差 3 个点）
            TreeMap<Integer, List<TextPosition>> rows = new TreeMap<>();
            for (TextPosition tp : horizontal) {
                int y = Math.round(tp.getYDirAdj() / 3f) * 3;
                rows.computeIfAbsent(y, k -> new ArrayList<>()).add(tp);
            }

            System.out.println("识别出 " + rows.size() + " 个视觉行（含旋转水印碎片）");
            System.out.println("页面旋转角: " + page.getRotation());
            System.out.println("只显示字符数 >= 5 的行（真实文本行）");
            System.out.println();

            int shown = 0;
            for (Map.Entry<Integer, List<TextPosition>> e : rows.entrySet()) {
                List<TextPosition> row = e.getValue();
                if (row.size() < 5) {
                    continue;
                }
                row.sort((a, b) -> Float.compare(a.getXDirAdj(), b.getXDirAdj()));

                // 按 x 间隔切分成"单元格"：间隔 > 12 个点视为新单元格
                List<StringBuilder> cells = new ArrayList<>();
                List<Float> cellX = new ArrayList<>();
                StringBuilder cur = new StringBuilder();
                float prevX = -1;
                float startX = 0;
                for (TextPosition tp : row) {
                    if (prevX >= 0 && tp.getXDirAdj() - prevX > 12) {
                        cells.add(cur);
                        cellX.add(startX);
                        cur = new StringBuilder();
                        startX = tp.getXDirAdj();
                    }
                    if (cur.length() == 0) {
                        startX = tp.getXDirAdj();
                    }
                    cur.append(tp.getUnicode());
                    prevX = tp.getXDirAdj() + tp.getWidthDirAdj();
                }
                cells.add(cur);
                cellX.add(startX);

                StringBuilder line = new StringBuilder();
                for (int i = 0; i < cells.size(); i++) {
                    if (i > 0) {
                        line.append("  |  ");
                    }
                    line.append(String.format("@%.0f:%s", cellX.get(i), cells.get(i).toString().strip()));
                }

                System.out.printf("y=%-6d %s%n", e.getKey(), line);

                if (++shown >= 40) {
                    System.out.println("... (省略剩余行)");
                    break;
                }
            }
        }
    }

    /** 记录每个字符的位置 */
    private static final class PositionStripper extends PDFTextStripper {
        private final List<TextPosition> positions = new ArrayList<>();

        PositionStripper() throws java.io.IOException {
            super();
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) {
            positions.addAll(textPositions);
        }
    }

    private PositionDemo() {
    }
}
