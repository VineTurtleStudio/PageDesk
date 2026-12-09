package io.github.IronPlumeInk.pagedesk;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;

/**
 * 版面复核图：把栏、行、段落、页眉页脚、图块按颜色画在页图上，行号就是阅读顺序。
 *
 * 调阈值时最怕"数值看着对、其实判歪了"——一行一行读 layout.jsonl 根本看不出哪条框错了。
 * 画出来一眼就知道：行框有没有把两行并成一行、照片是不是只框住了半边、页码有没有被当成正文。
 *
 * 预览图按 1800 宽封顶缩放，原分辨率的大图不重画一遍（300dpi 的 A4 画 ARGB 会吃掉 200MB）。
 */
public final class LayoutOverlay {

    private static final int MAX_WIDTH = 1800;
    private static final Color COL = new Color(0, 150, 90);
    private static final Color LINE = new Color(215, 45, 45);
    private static final Color PARA = new Color(240, 170, 30);
    private static final Color IMAGE = new Color(40, 95, 215);
    private static final Color HEADFOOT = new Color(160, 60, 180);
    private static final Color CELL = new Color(0, 175, 175);
    private static final Color VTEXT = new Color(200, 0, 170);
    private static final Color TEXT = new Color(40, 40, 40);

    private LayoutOverlay() {
    }

    public static void write(GrayImage img, LayoutAnalyzer.Result r, Path out, boolean rtl)
            throws IOException {
        int scale = Math.max(1, img.width / MAX_WIDTH);
        int w = Math.max(1, img.width / scale);
        int h = Math.max(1, img.height / scale);
        BufferedImage canvas = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img.toBufferedImage(), 0, 0, w, h, null);
        float k = 1f / scale;

        // 栏：绿框（按阅读顺序编号，rtl 页从右往左）
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
        for (LayoutAnalyzer.Column c : r.cols()) {
            LayoutAnalyzer.Box b = c.box();
            g.setColor(COL);
            g.setStroke(new BasicStroke(2f));
            g.drawRect(b.x0() / scale, b.y0() / scale, (b.x1() - b.x0()) / scale,
                    (b.y1() - b.y0()) / scale);
            g.drawString("C" + (c.index() + 1), b.x0() / scale + 3, Math.max(12, b.y0() / scale - 4));
        }

        // 图块：蓝框
        g.setColor(IMAGE);
        g.setStroke(new BasicStroke(2.5f));
        for (LayoutAnalyzer.Box b : r.blocks()) {
            g.drawRect(b.x0() / scale, b.y0() / scale,
                    Math.max(1, (b.x1() - b.x0()) / scale), Math.max(1, (b.y1() - b.y0()) / scale));
        }

        // 段落：橙色细框（同一栏内成段的行）
        g.setColor(PARA);
        g.setStroke(new BasicStroke(1f));
        for (LayoutAnalyzer.Para p : r.paras()) {
            g.drawRect(p.x0() / scale, p.y0() / scale,
                    Math.max(1, (p.x1() - p.x0()) / scale), Math.max(1, (p.y1() - p.y0()) / scale));
        }

        // 页眉页脚：紫框
        g.setColor(HEADFOOT);
        g.setStroke(new BasicStroke(2f));
        for (LayoutAnalyzer.Box b : r.header()) {
            g.drawRect(b.x0() / scale, b.y0() / scale,
                    Math.max(1, (b.x1() - b.x0()) / scale), Math.max(1, (b.y1() - b.y0()) / scale));
        }
        for (LayoutAnalyzer.Box b : r.footer()) {
            g.drawRect(b.x0() / scale, b.y0() / scale,
                    Math.max(1, (b.x1() - b.x0()) / scale), Math.max(1, (b.y1() - b.y0()) / scale));
        }

        // 行：红框 + 阅读顺序号；跨栏/页眉页脚的行只画框不编号
        List<LayoutAnalyzer.Line> order = new ArrayList<>(r.lines());
        g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
        for (LayoutAnalyzer.Line l : order) {
            Color c = l.span() ? PARA : LINE;
            if ("header".equals(l.kind()) || "footer".equals(l.kind())) c = HEADFOOT;
            else if ("vtext".equals(l.kind())) c = VTEXT;
            else if ("text".equals(l.kind()) && l.cells() >= 2) c = CELL;
            g.setColor(c);
            g.setStroke(new BasicStroke(1f));
            g.drawRect(l.x0() / scale, l.y0() / scale,
                    Math.max(1, (l.x1() - l.x0()) / scale), Math.max(1, l.h() / scale));
        }
        int ord = 0;
        List<LayoutAnalyzer.Line> seq = new ArrayList<>();
        if (!r.cols().isEmpty()) {
            // 多栏：按栏（阅读顺序）逐栏编号，和 layout.jsonl 里 boxes 的顺序一致
            for (LayoutAnalyzer.Column c : r.cols()) seq.addAll(c.lines());
        } else {
            for (LayoutAnalyzer.Line l : order) {
                if ("text".equals(l.kind())) seq.add(l);
            }
            seq.sort((a, b) -> Integer.compare(a.y0(), b.y0()));
        }
        for (LayoutAnalyzer.Line l : seq) {
            if (!"text".equals(l.kind())) continue;
            ord++;
            g.setColor(TEXT);
            g.drawString(String.valueOf(ord), Math.max(0, l.x0() / scale - 14),
                    Math.max(9, l.y1() / scale - 1));
        }

        // 图例
        g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        g.setColor(new Color(255, 255, 255, 200));
        g.fillRect(4, 4, 470, 16);
        g.setColor(TEXT);
        g.drawString("col=green line=red cell=teal para=orange img=blue hf=purple vtext=magenta",
                6, 16);

        ImageIO.write(canvas, "png", out.toFile());
        g.dispose();
    }
}
