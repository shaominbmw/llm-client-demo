package com.wuxi.ai.rag;


import com.wuxi.ai.model.Chunk;
import com.wuxi.ai.model.Page;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 表格抽取器：把 PDF 表格拆成「一行一个 chunk」，追加到常规 chunk 之外。
 *
 * ── 为什么是"追加"而不是"替换" ──
 *   全页坐标重建风险太大：实测第 16 页会把章节号 "2.6" 丢掉，
 *   而章节号一丢，`isHeading` 就失效，整份文档的章节结构全乱。
 *
 *   所以保留原有文本管道不动，只把表格额外抽出来作为补充。
 *   参数类问题命中这些精准小 chunk，正文类问题仍走原管道。
 *
 * ── 效果对比 ──
 *   原管道（表格被压平）：
 *     "…最大臂展 2730mm手腕部最大负载 50 kg安装条件 地面安装防护等级 IP65(手腕部分)/IP54…"
 *     → 「防护等级」被 500 字稀释，检索排第 31 名
 *
 *   本抽取器产出：
 *     "表2-2 性能参数 | 防护等级 | IP65(手腕部分)/IP54(其它部分)"
 *     → 20 字，全是答案，向量信号 100% 纯
 */
public final class TableChunkExtractor {

    /** 匹配 "表 2-2" / "表2-2" 形式的表格标题 */
    private static final Pattern TABLE_CAPTION = Pattern.compile("表\\s*(\\d+)\\s*-\\s*(\\d+)");

    /** 少于这么多数据行的块，多半是误判，不要 */
    private static final int MIN_ROWS = 3;

    /**
     * @param textPages 已经解析好的文本页（用来找表格标题），可为 null
     * @return 表格行 chunk，id 形如 docId#T12-3（第 12 页第 3 行）
     */
    public List<Chunk> extract(Path pdf, String docId, List<Page> textPages) throws IOException {
        List<Chunk> out = new ArrayList<>();

        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            PositionedStripper stripper = new PositionedStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(doc.getNumberOfPages());
            stripper.getText(doc);

            List<List<TextPosition>> pages = stripper.pages();
            TableReconstructor recon = new TableReconstructor();

            for (int p = 0; p < pages.size(); p++) {
                int pageNo = p + 1;
                List<TableReconstructor.Row> rows = recon.toRows(pages.get(p));
                if (rows.isEmpty()) {
                    continue;
                }

                List<int[]> blocks = findTableBlocks(rows);
                if (blocks.isEmpty()) {
                    continue;
                }

                String caption = findCaption(textPages, pageNo);
                // 章节名用页码，不用 PDF 里那句不可靠的标题
                // （"表 2-2，机器人工作空间图见图 2-8。" 是正文，不是表名）
                String sectionLabel = "表格 P" + pageNo;
                int blockIdx = 0;
                for (int[] block : blocks) {
                    blockIdx++;
                    List<TableReconstructor.Row> tableRows = rows.subList(block[0], block[1]);
                    if (tableRows.size() < MIN_ROWS) {
                        continue;
                    }
                    List<String> lines = toChunkLines(tableRows);
                    int rowSeq = 0;
                    for (String line : lines) {
                        if (line.isBlank()) {
                            continue;
                        }
                        out.add(new Chunk(docId + "#T" + pageNo + "-" + blockIdx + "-" + (rowSeq++),
                                docId, -1, sectionLabel, pageNo, pageNo, line));
                    }
                }
            }
        }
        return out;
    }

    /** 找出连续的表格行区间 [from, to) */
    private List<int[]> findTableBlocks(List<TableReconstructor.Row> rows) {
        List<int[]> blocks = new ArrayList<>();
        int i = 0;
        while (i < rows.size()) {
            if (!rows.get(i).looksLikeTableRow()) {
                i++;
                continue;
            }
            int j = i;
            while (j < rows.size() && rows.get(j).looksLikeTableRow()) {
                j++;
            }
            // 真实表格：行数够多，且列数稳定。
            // 水印劈出来的假表格通常只有 2–3 行，列数还忽多忽少。
            if (j - i >= MIN_ROWS && columnStable(rows, i, j)) {
                blocks.add(new int[]{i, j});
            }
            i = j;
        }
        return blocks;
    }

    /** 块内列数是否稳定（允许 ±1） */
    private boolean columnStable(List<TableReconstructor.Row> rows, int from, int to) {
        int min = Integer.MAX_VALUE;
        int max = 0;
        for (int k = from; k < to; k++) {
            int c = rows.get(k).cells().size();
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        return max - min <= 1;
    }

    /**
     * 把表格行转成「一行一个 chunk」的文本。
     *
     * 刻意【不】拼接表格标题：这份 PDF 的标题提取不可靠
     * （"表 2-2" 常和前置正文粘连成 "表 2-2，机器人工作空间图见图 2-8。"）。
     * 标题污染会稀释 chunk，所以只保留行内单元格，页码放进元数据。
     */
    private List<String> toChunkLines(List<TableReconstructor.Row> rows) {
        List<String> out = new ArrayList<>();
        for (TableReconstructor.Row row : rows) {
            List<TableReconstructor.Cell> cells = row.cells();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) {
                    sb.append(" | ");
                }
                sb.append(cells.get(i).text());
            }
            String line = sb.toString().strip();
            if (line.length() >= 4) {
                out.add(line);
            }
        }
        return out;
    }

    /** 在页面文本里找 "表 X-Y" 标题 */
    private String findCaption(List<Page> textPages, int pageNo) {
        if (textPages == null || pageNo > textPages.size()) {
            return null;
        }
        String text = textPages.get(pageNo - 1).text();
        if (text == null) {
            return null;
        }
        Matcher m = TABLE_CAPTION.matcher(text);
        if (m.find()) {
            // 从 "表 X-Y" 开始截取，遇到换行或 24 字为止。
            // 不能整行取——表格前那句正文（"性能参数见表 2-2…"）不是标题。
            int end = Math.min(text.length(), m.start() + 24);
            int nl = text.indexOf('\n', m.start());
            if (nl > 0 && nl < end) {
                end = nl;
            }
            String cap = text.substring(m.start(), end).strip();
            return cap.isEmpty() ? ("表" + m.group(1) + "-" + m.group(2)) : cap;
        }
        return null;
    }
}
