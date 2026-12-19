package com.wuxi.ai.rag;


import com.wuxi.ai.model.Page;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 带坐标的文本提取器：一次性拿到每页所有字符及其 (x, y)。
 *
 * PDFBox 默认的 getText() 会直接拼成字符串，坐标信息就丢了。
 * 表格重建需要坐标，所以重写 writeString 把 TextPosition 收集下来。
 */
public final class PositionedStripper extends PDFTextStripper {

    private final List<List<TextPosition>> pages = new ArrayList<>();
    private List<TextPosition> current;

    public PositionedStripper() throws IOException {
        super();
        // 与既有流程保持一致：不按坐标重排（否则中文会被页眉水印打断）
        setSortByPosition(false);
    }

    @Override
    protected void startPage(PDPage page) throws IOException {
        current = new ArrayList<>();
        pages.add(current);
        super.startPage(page);
    }

    @Override
    protected void writeString(String text, List<TextPosition> textPositions) {
        if (current == null) {
            current = new ArrayList<>();
            pages.add(current);
        }
        current.addAll(textPositions);
    }

    /** 每页的字符列表，顺序与文档一致 */
    public List<List<TextPosition>> pages() {
        return pages;
    }
}
