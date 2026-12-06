package com.wuxi.ai.rag;

import org.apache.pdfbox.text.TextPosition;

import java.util.ArrayList;
import java.util.List;

/**
 * 表格重建：用字符坐标还原 PDF 表格结构。
 *
 * ── 为什么需要它 ──
 *   PDFBox 默认把表格压平成一串文字：
 *     "…最大臂展 2730mm手腕部最大负载 50 kg安装条件 地面安装防护等级 IP65(手腕部分)/IP54(其它部分)…"
 *   参数名和值粘在一起，「防护等级」这条信息被 500 字稀释，
 *   向量检索时排到第 31 名，答不出来。
 *
 * ── 原理 ──
 *   PDF 里每个字符都有坐标。表格的物理特征很明确：
 *     同一行的字符 y 相同
 *     同一列的字符 x 对齐
 *   所以：按 y 聚成行 → 按 x 间隔切单元格 → 得到 (行, 列) 结构。
 *
 * ── 坐标实测（第 16 页 表2-2）──
 *   y=675  @161:防护等级  |  @342:IP65(手腕部分)/IP54(其它部分)
 *   y=705  @161:本体重量  |  @401:637kg
 *   单元格之间 x 间隔 150+ 点，同行内 y 差 < 2 点，分离得很干净。
 *
 * ── 噪音处理 ──
 *   这批 PDF 有一层散落的水印字符（单个数字、冒号），会混进单元格：
 *     "@-59:01重复定位精度"  → 应还原成 "重复定位精度"
 *     "@338:袁"              → 应整体丢弃
 *   处理规则：
 *     1. 长度 <= 1 的单元格丢弃（水印基本是单字符）
 *     2. 含中文的单元格，去掉开头的水印字符
 *     3. 中文中间的孤立数字去掉（"最大2负载" → "最大负载"）
 *   注意：不能盲目去掉末尾数字，否则 "IP65" 会被破坏。
 */
public final class TableReconstructor {

    /** 同一行的 y 容差（点）。实测同行内 y 差 < 2 */
    private static final float ROW_TOLERANCE = 3.5f;

    /** 判定新单元格的 x 间隔（点）。中文正文的字间距约 12，表格列间距 150+ */
    private static final float COL_GAP = 20f;

    /** 至少几个单元格才算表格行 */
    private static final int MIN_CELLS = 2;

    /** 至少连续几行才算表格（避免把普通段落误判） */
    private static final int MIN_TABLE_ROWS = 3;

    public record Cell(float x, String text) {
    }

    public record Row(float y, List<Cell> cells) {
        public String flatText() {
            StringBuilder sb = new StringBuilder();
            for (Cell c : cells) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(c.text());
            }
            return sb.toString().strip();
        }

        public boolean looksLikeTableRow() {
            if (cells.size() < MIN_CELLS) {
                return false;
            }
            // 表格单元格都很短（标签或值）。出现 40+ 字的长单元格，
            // 说明这是被水印"劈开"的正文句子，不是表格行。
            int maxLen = 0;
            int total = 0;
            for (Cell c : cells) {
                maxLen = Math.max(maxLen, c.text().length());
                total += c.text().length();
            }
            return maxLen <= 40 && total <= 110;
        }
    }

    /** 一页的布局结果 */
    public record PageLayout(String text, int tableCount, int tableRowCount) {
    }

    /**
     * 把一页的字符坐标转成带 Markdown 表格的文本。
     *
     * 表格区域输出成：
     *   | 防护等级 | IP65(手腕部分)/IP54(其它部分) |
     * 非表格区域按行拼成普通文本。
     */
    public PageLayout layout(List<TextPosition> positions) {
        List<Row> rows = toRows(positions);
        if (rows.isEmpty()) {
            return new PageLayout("", 0, 0);
        }

        // 标记哪些连续行构成表格
        boolean[] inTable = markTableRows(rows);

        StringBuilder out = new StringBuilder();
        int tableCount = 0;
        int tableRows = 0;
        int i = 0;
        while (i < rows.size()) {
            if (inTable[i]) {
                // 收集连续的表格行
                int j = i;
                while (j < rows.size() && inTable[j]) {
                    j++;
                }
                List<Row> block = rows.subList(i, j);
                tableCount++;
                tableRows += block.size();
                out.append('\n');
                for (Row r : block) {
                    out.append("| ");
                    for (Cell c : r.cells()) {
                        out.append(c.text()).append(" | ");
                    }
                    out.append('\n');
                }
                out.append('\n');
                i = j;
            } else {
                String line = rows.get(i).flatText();
                if (!line.isEmpty()) {
                    out.append(line).append('\n');
                }
                i++;
            }
        }
        return new PageLayout(out.toString().strip(), tableCount, tableRows);
    }

    /** 把字符按 y 聚成行，行内按 x 聚成单元格 */
    public List<Row> toRows(List<TextPosition> positions) {
        if (positions == null || positions.isEmpty()) {
            return List.of();
        }

        // ① 按 y 排序后聚类成行
        List<TextPosition> sorted = new ArrayList<>(positions);
        sorted.sort((a, b) -> Float.compare(a.getYDirAdj(), b.getYDirAdj()));

        List<List<TextPosition>> groups = new ArrayList<>();
        List<Float> groupY = new ArrayList<>();
        for (TextPosition tp : sorted) {
            if (groups.isEmpty() || Math.abs(tp.getYDirAdj() - groupY.get(groupY.size() - 1)) > ROW_TOLERANCE) {
                groups.add(new ArrayList<>());
                groupY.add(tp.getYDirAdj());
            }
            groups.get(groups.size() - 1).add(tp);
        }

        // ② 每行内部按 x 切成单元格
        List<Row> rows = new ArrayList<>();
        for (int g = 0; g < groups.size(); g++) {
            List<TextPosition> chars = groups.get(g);
            chars.sort((a, b) -> Float.compare(a.getXDirAdj(), b.getXDirAdj()));

            List<Cell> cells = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            float cellX = chars.get(0).getXDirAdj();
            float prevEnd = -1;

            for (TextPosition tp : chars) {
                float x = tp.getXDirAdj();
                if (prevEnd >= 0 && x - prevEnd > COL_GAP) {
                    addCell(cells, cellX, cur);
                    cur = new StringBuilder();
                    cellX = x;
                }
                cur.append(tp.getUnicode());
                prevEnd = x + tp.getWidthDirAdj();
            }
            addCell(cells, cellX, cur);

            if (!cells.isEmpty()) {
                Row row = new Row(groupY.get(g), cells);
                // 垃圾行直接丢弃，不要留到后面打断表格的连续性
                if (!isJunkRow(row)) {
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    /**
     * 判断是不是水印产生的垃圾行。
     *
     * 这批 PDF 的水印是一串散落的数字和冒号，按 y 聚行后会形成
     * ":0"、":2"、"-"、"媛2" 这样的碎片行。
     * 它们夹在真实表格行中间，会让"连续 N 行"的表格判定失败。
     *
     * ⚠️ 陷阱：章节号 "2.6"、"2.5.1" 也全是数字和点，不能被误判成水印。
     *    第一版就因为这个把标题编号删掉了，导致 `isHeading` 失效。
     */
    private boolean isJunkRow(Row row) {
        List<Cell> cells = row.cells();

        // 章节号所在的行绝不当垃圾（"2.6" 可能单独成行）
        if (looksLikeSectionNumber(row.flatText())) {
            return false;
        }

        // 只有一个很短单元格的行
        if (cells.size() == 1 && cells.get(0).text().length() <= 2) {
            return true;
        }

        // 所有单元格都只有数字和标点（没有任何字母/汉字）
        boolean allPunct = true;
        for (Cell c : cells) {
            if (c.text().codePoints().anyMatch(Character::isLetter)) {
                allPunct = false;
                break;
            }
        }
        if (allPunct) {
            return true;
        }

        // 全是 1–2 字符的短碎片（水印成串出现时的典型形态）
        int shortCells = 0;
        for (Cell c : cells) {
            if (c.text().length() <= 2) {
                shortCells++;
            }
        }
        return shortCells == cells.size();
    }

    /** 形如 2.6 / 2.5.1 / 3.4.2.4 的章节号 */
    private boolean looksLikeSectionNumber(String s) {
        if (s == null) {
            return false;
        }
        // 去空格：按坐标切分时 "2.6" 可能被切成 "2" 和 ".6" 两个单元格，
        // 拼起来是 "2 .6"，直接匹配会失败。
        String t = s.replaceAll("\\s+", "").strip();
        return t.matches("^\\d+(\\.\\d+)+.*");
    }

    private void addCell(List<Cell> cells, float x, StringBuilder raw) {
        String cleaned = cleanCell(raw.toString());
        if (cleaned.isEmpty()) {
            return;
        }
        // 纯标点/数字的短碎片是水印，直接丢弃。
        // 注意：不能丢 "6 Axis"、"±180°"、"637kg" 这类真实值——
        // 它们含字母或特殊符号，不会被这条规则命中。
        if (isNoiseCell(cleaned)) {
            return;
        }
        cells.add(new Cell(x, cleaned));
    }

    /** 纯数字/标点且很短的单元格 = 水印碎片 */
    private boolean isNoiseCell(String s) {
        return s.length() <= 2 && s.matches("^[0-9:;,.\\-\\s]+$");
    }

    /**
     * 清理单元格里的水印噪点。
     *
     * 只对含中文的单元格做激进清理——数值单元格（IP65、637kg）必须原样保留。
     */
    String cleanCell(String raw) {
        String t = raw.strip();
        if (t.isEmpty()) {
            return "";
        }

        boolean hasCjk = t.codePoints().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF);

        if (hasCjk) {
            // 开头的水印串：数字/冒号/分号/点/连字符
            t = t.replaceAll("^[0-9:;,.\\-]+", "");
            // 中文中间的孤立数字（"最大2负载" → "最大负载"）
            t = t.replaceAll("(?<=[\\u4e00-\\u9fff])[0-9]{1,2}(?=[\\u4e00-\\u9fff])", "");
            t = t.strip();
        }

        // 单字符几乎都是水印（中文单字标签极少见）
        if (t.length() <= 1) {
            return "";
        }
        return t;
    }

    /**
     * 标记连续的表格行。
     *
     * 判定：连续 MIN_TABLE_ROWS 行以上，每行都有 >= MIN_CELLS 个单元格，
     * 且这些行的单元格数波动不大（列数稳定）。
     */
    private boolean[] markTableRows(List<Row> rows) {
        int n = rows.size();
        boolean[] inTable = new boolean[n];
        int i = 0;
        while (i < n) {
            if (!rows.get(i).looksLikeTableRow()) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && rows.get(j).looksLikeTableRow()) {
                j++;
            }
            int runLength = j - i;
            if (runLength >= MIN_TABLE_ROWS && columnCountStable(rows, i, j)) {
                for (int k = i; k < j; k++) {
                    inTable[k] = true;
                }
            }
            i = j;
        }
        return inTable;
    }

    /** 列数是否稳定（允许 ±1 的波动，容忍缺失单元格） */
    private boolean columnCountStable(List<Row> rows, int from, int to) {
        int min = Integer.MAX_VALUE;
        int max = 0;
        for (int k = from; k < to; k++) {
            int c = rows.get(k).cells().size();
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        return max - min <= 1;
    }
}
