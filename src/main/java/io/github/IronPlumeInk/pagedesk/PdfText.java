package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 原生文字层提取：PDF 里本来就有文字（不是扫描图）时，直接按行取文字和它的外框，
 * 坐标是 PDF 页面空间（点），跟我们的输出图无关——回写 PDF 或叠不可见文字层时直接可用。
 *
 * 有文字层的页通常不需要纠斜（字是矢量的，天然是正的），这一步是"零成本的高保真来源"。
 */
public final class PdfText {

    /** 一行文字：外框用 PDF 页面点坐标（左上原点，y 向下为正）。 */
    public record Line(float x0, float y0, float x1, float y1, String text) {
    }

    /** 页里至少这么多非空白字符才算"有文字层"，否则当成扫描页。 */
    public static final int MIN_CHARS = 20;

    private PdfText() {
    }

    /** 取一页的按行文字；没有文字层返回空列表。 */
    public static List<Line> lines(PDDocument doc, int pageNo) throws IOException {
        LineStripper stripper = new LineStripper();
        stripper.setStartPage(pageNo);
        stripper.setEndPage(pageNo);
        stripper.setSortByPosition(true);
        stripper.setSuppressDuplicateOverlappingText(true);
        stripper.getText(doc);
        if (stripper.chars < MIN_CHARS) return List.of();
        return stripper.lines;
    }

    private static final class LineStripper extends PDFTextStripper {
        private final List<Line> lines = new ArrayList<>();
        private int chars;

        LineStripper() throws IOException {
            super();
        }

        @Override
        protected void writeString(String text, List<TextPosition> positions) {
            if (positions == null || positions.isEmpty()) {
                String t = text == null ? "" : text.strip();
                if (!t.isEmpty()) chars += t.length();
                return;
            }
            float minX = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;
            for (TextPosition p : positions) {
                float x = p.getXDirAdj();
                float yBase = p.getYDirAdj();
                float h = p.getHeightDir();
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x + p.getWidthDirAdj());
                minY = Math.min(minY, yBase - h);
                maxY = Math.max(maxY, yBase);
            }
            String t = text == null ? "" : text.replaceAll("\\s+", " ").strip();
            if (t.isEmpty()) return;
            chars += t.length();
            lines.add(new Line(minX, minY, maxX, maxY, t));
        }
    }
}
