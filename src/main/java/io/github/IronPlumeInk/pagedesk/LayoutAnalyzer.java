package io.github.IronPlumeInk.pagedesk;

import java.util.ArrayList;
import java.util.List;

/**
 * 版面结构：把一页切成"栏 → 行"，给出每栏和每行的外框，坐标就在输出图的像素空间里。
 *
 * 为什么要这一步：OCR 引擎遇到双栏/三栏页，最常见的错法是横着读穿栏缝，
 * 一句左栏的话接上一句右栏的话。先把栏位和阅读顺序给出来，下游把 OCR 框按栏归档，
 * 拼接顺序才不会乱；页眉、页脚这种真跨栏的块标成 col=-1，不参与栏内排序。
 *
 * 顺序很重要：**先定栏，再切行**。反过来（先按整页行投影切行、再分栏）在两栏共用
 * 基线时会出事——左右两栏同一高度的字被连成一条"通栏长行"，于是每一行都像页眉。
 */
public final class LayoutAnalyzer {

    public record Box(int x0, int y0, int x1, int y1) {
    }

    /** 一栏：外框 + 栏内的行（行按 y 递增）。 */
    public record Column(int index, Box box, List<Line> lines) {
    }

    /** col=-1 表示整行真跨栏（页眉/页脚/表格线），不参与栏内顺序。
     *  kind：text=文字行，image=图像块（整块暗、没字形），span=跨栏块。 */
    public record Line(int col, String kind, int x0, int y0, int x1, int y1) {

        public boolean span() {
            return col < 0;
        }
    }

    public record Result(int columns, boolean multi, List<Column> cols, List<Line> lines,
                         List<Box> blocks, String note) {
    }

    /** 工作分辨率上限：宽度超过就按整数倍缩小，投影统计不需要原始精度。 */
    private static final int TARGET_WIDTH = 1200;
    /** 一行至少得有这么大比例的墨迹才算文字行。 */
    private static final double MIN_ROW_INK = 0.008;
    /** 行带之间的小空隙按"较高那带高度的这个比例"合并：降部/重音这类碎带并回主行，
     *  但两条独立正文行之间的行距远大于这个比例，不会被误合。 */
    private static final double BAND_MERGE = 0.20;

    /** 合并空隙的绝对上限（分析尺度像素）。没有这个上限时，一个高带（插图块、大标题）
     *  会把后面每一行都按"较高带 × 20%"吞进来，滚雪球成一个巨型行带。 */
    private static final int MAX_BAND_GAP = 12;
    /** 栏缝最窄宽度（页宽比例），再窄就当成字间空隙而不是栏目分界。 */
    private static final double MIN_GAP = 0.02;
    /** 栏缝内允许的墨迹（占整页高度的比例）。 */
    private static final double GAP_INK = 0.015;
    /** 单栏最小宽度，太窄的碎片并到邻栏。 */
    private static final double MIN_COL = 0.10;
    /** 超过这么多栏就认为判定不可靠，退回单栏。 */
    private static final int MAX_COLS = 4;
    /** 局部纸面基线的统计块尺寸（分析尺度像素）。 */
    private static final int TILE = 32;
    /** 比局部纸色暗这么多才算墨迹。 */
    private static final int INK_DELTA = 40;
    /** 局部底色最小值滤波半径（窗 = 2R+1），要大于字笔画半宽。 */
    private static final int MIN_FILTER_R = 12;
    /** 比局部底色暗这么多才算墨迹。 */
    private static final int INK_CONTRAST = 32;
    /** 块内墨迹占比超过这个、且高度超过页高这个比例，判成图像块而不是文字行。 */
    private static final double IMAGE_DENSITY = 0.55;
    private static final double IMAGE_MIN_H = 0.06;

    private LayoutAnalyzer() {
    }

    /**
     * @param img     已纠斜/压平后的页图（就是最终输出图）
     * @param content 参与统计的区域（版心）；null 表示整页
     * @param rtl     阅读顺序是否从右往左（竖排古籍、部分日漫）
     */
    public static Result analyze(GrayImage img, BorderCropper.Box content, boolean rtl) {
        int k = Math.max(1, img.width / TARGET_WIDTH);
        GrayImage work = k == 1 ? img : img.downscale(k);

        int rx0 = 0;
        int ry0 = 0;
        int rx1 = work.width;
        int ry1 = work.height;
        if (content != null) {
            rx0 = clamp(content.x() / k, 0, work.width - 2);
            ry0 = clamp(content.y() / k, 0, work.height - 2);
            rx1 = clamp((content.x() + content.w()) / k, rx0 + 2, work.width);
            ry1 = clamp((content.y() + content.h()) / k, ry0 + 2, work.height);
        }
        int regionW = rx1 - rx0;
        int regionH = ry1 - ry0;

        int[] hist = new int[256];
        for (int y = ry0; y < ry1; y++) {
            int row = y * work.width;
            for (int x = rx0; x < rx1; x++) hist[work.data[row + x] & 0xFF]++;
        }
        int paper = percentile(hist, regionW * regionH, 0.90);
        // 阈值 = min(大津, 纸面-45)：大津在近白页会压得很低，纸面基准负责兜底
        int thr = Math.min(otsu(hist, regionW * regionH), paper - 45);

        // 逐块纸面基线：扫描件的照明梯度、装订阴影、边缘暗角会把"纸"压到 150 以下，
        // 整页一个阈值就会把整条阴影带当成墨迹——行投影永远不为空，一行都切不出来。
        // 按 32px 块取 90 分位当局部纸色，比局部纸色暗 40 以上才算墨。
        // 每列的纸面亮度（95 分位）：扫描照明沿扫描方向渐变，只有按列取基准，
        // 才能同时容忍左暗右亮和装订阴影，并把"整列都是照片"的列区分出来。
        int[] colPaper = new int[regionW];
        int[] colHist = new int[256];
        for (int x = rx0; x < rx1; x++) {
            java.util.Arrays.fill(colHist, 0);
            int n = 0;
            for (int y = ry0; y < ry1; y++) {
                colHist[work.data[y * work.width + x] & 0xFF]++;
                n++;
            }
            colPaper[x - rx0] = percentile(colHist, n, 0.95);
        }

        byte[] ink = new byte[work.width * work.height];
        int tw = (regionW + TILE - 1) / TILE;
        int tH = (regionH + TILE - 1) / TILE;
        int[] tilePaper = new int[tw * tH];
        boolean[] tilePhoto = new boolean[tw * tH];
        int[] tileHist = new int[256];
        for (int ty = 0; ty < tH; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                java.util.Arrays.fill(tileHist, 0);
                int x0 = rx0 + tx * TILE;
                int x1 = Math.min(rx1, x0 + TILE);
                int y0 = ry0 + ty * TILE;
                int y1 = Math.min(ry1, y0 + TILE);
                int n = 0;
                int max = 0;
                int min = 255;
                int ref = 0;
                for (int x = x0; x < x1; x++) ref = Math.max(ref, colPaper[x - rx0]);
                for (int y = y0; y < y1; y++) {
                    int row = y * work.width;
                    for (int x = x0; x < x1; x++) {
                        int v = work.data[row + x] & 0xFF;
                        tileHist[v]++;
                        if (v > max) max = v;
                        if (v < min) min = v;
                        n++;
                    }
                }
                int p95 = percentile(tileHist, n, 0.95);
                // 一块里没有"纸"：95 分位明显低于该列纸色，块内又有明暗起伏（照片总有梯度/噪点，
                // 纯色块不会）——两者同时成立才判照片，避免把密排粗体字块误当插图。
                tilePhoto[ty * tw + tx] = ref >= 80 + INK_DELTA
                        && p95 < ref - 25 && (max - min) > 18;
                tilePaper[ty * tw + tx] = Math.max(INK_DELTA + 1, ref);
            }
        }
        // 墨迹 = 比"局部底色"暗 INK_CONTRAST 以上的像素。局部底色用 25×25 最大值滤波：
        // 字笔画在 1200 宽的分析图上只有 2~6px，滤波窗一定跨过笔画取到纸；而装订阴影、
        // 照明梯度、页边暗角这类低频变化会被原样保留成"底色"，于是不再被误当墨迹。
        // 照片、色块这种整片中间调同理——块内几乎每个像素都接近自身底色，不会产生墨迹，
        // 上下文字行也就不会被一块照片连成贯通的巨型行带。
        // 先做 3×3 平滑：扫描噪点（±20 以上）会被最大值滤波抬成"底色的高频峰值"，
        // 于是纸面噪点看起来处处比底色暗 40，整页都成了墨迹、一行都切不出来。
        GrayImage smooth = boxBlur3(work);
        int[] bg = maxFilter(smooth, MIN_FILTER_R);
        // 图块外扩一格：照片边缘的块一半纸一半图，判据常常漏掉，留下的那几像素墨迹
        // 会把照片右边的文字行和左边串成一条贯通行带。
        boolean[] dilated = tilePhoto.clone();
        for (int ty = 0; ty < tH; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                if (!tilePhoto[ty * tw + tx]) continue;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = tx + dx;
                        int ny = ty + dy;
                        if (nx < 0 || ny < 0 || nx >= tw || ny >= tH) continue;
                        dilated[ny * tw + nx] = true;
                    }
                }
            }
        }
        tilePhoto = dilated;
        for (int y = ry0; y < ry1; y++) {
            int row = y * work.width;
            int ty = (y - ry0) / TILE;
            for (int x = rx0; x < rx1; x++) {
                if (tilePhoto[ty * tw + (x - rx0) / TILE]) continue;
                int v = smooth.data[row + x] & 0xFF;
                if ((bg[row + x] & 0xFF) - v >= INK_CONTRAST) ink[row + x] = 1;
            }
        }
        // 照片块合并成外框（同行/同列的相邻块连成一片）
        List<Box> blocks = photoBlocks(tilePhoto, tw, tH, regionW, regionH, k, rx0, ry0);

        // ---- 1. 全页列投影 → 栏缝 → 栏位（不排除任何行；页眉只占很少高度，填不平栏缝）
        int[] colInk = new int[regionW];
        for (int y = ry0; y < ry1; y++) {
            int row = y * work.width;
            for (int x = rx0; x < rx1; x++) {
                if (ink[row + x] != 0) colInk[x - rx0]++;
            }
        }
        if (System.getProperty("pagedesk.debug.layout") != null) {
            int bestX = 0;
            for (int i = 1; i < regionW; i++) if (colInk[i] > colInk[bestX]) bestX = i;
            StringBuilder sb = new StringBuilder("[layout] ink column peak x=" + (bestX + rx0)
                    + " ink=" + colInk[bestX] + "/" + regionH + " samples:");
            for (int x = 0; x < regionW; x += Math.max(1, regionW / 12)) {
                sb.append(x + rx0).append(':').append(colInk[x]).append(' ');
            }
            System.err.println(sb);
        }
        // 竖线清理：书脊折线、扫描边缘、装订胶带在"整列都有墨"时，行投影永远不为空，
        // 整页会被并成一条贯穿上下的巨型行带（实测只剩 1 行）。整列墨迹超过页高一半的，
        // 一律当结构线而不是文字，先把它的墨迹抹掉再统计。
        for (int x = 0; x < regionW; x++) {
            if (colInk[x] <= regionH * 0.5) continue;
            for (int y = ry0; y < ry1; y++) ink[y * work.width + rx0 + x] = 0;
            // 在"找栏缝"这一步仍把它当有墨：它是结构线，不是栏间空白，
            // 不然一条贯穿上下的折线会在正文中间造出一道假栏缝，把每行都拦腰截断。
            colInk[x] = regionH;
        }

        int gapInk = Math.max(1, (int) Math.round(regionH * GAP_INK));
        int minGapW = Math.max(6, (int) Math.round(regionW * MIN_GAP));

        List<int[]> gaps = new ArrayList<>();
        int gs = -1;
        for (int i = 0; i <= regionW; i++) {
            boolean blank = i == regionW || colInk[i] <= gapInk;
            if (blank) {
                if (gs < 0) gs = i;
            } else if (gs >= 0) {
                if (gs >= regionW * 0.03 && i <= regionW * 0.97 && i - gs >= minGapW) {
                    gaps.add(new int[]{gs, i});
                }
                gs = -1;
            }
        }

        List<int[]> cols = new ArrayList<>(); // {x0, x1} 相对 region
        int start = 0;
        for (int[] g : gaps) {
            if (g[0] > start) cols.add(new int[]{start, g[0]});
            start = Math.max(start, g[1]);
        }
        if (start < regionW) cols.add(new int[]{start, regionW});

        // 窄碎片并到邻栏
        List<int[]> merged = new ArrayList<>();
        for (int[] c : cols) {
            if (!merged.isEmpty() && c[1] - c[0] < regionW * MIN_COL) {
                int[] prev = merged.get(merged.size() - 1);
                merged.set(merged.size() - 1, new int[]{prev[0], c[1]});
            } else {
                merged.add(new int[]{c[0], c[1]});
            }
        }
        if (merged.size() > 1) {
            int[] last = merged.get(merged.size() - 1);
            if (last[1] - last[0] < regionW * MIN_COL) {
                int[] prev = merged.get(merged.size() - 2);
                merged.set(merged.size() - 2, new int[]{prev[0], last[1]});
                merged.remove(merged.size() - 1);
            }
        }
        if (merged.size() > MAX_COLS) {
            return new Result(1, false, List.of(), List.of(), blocks,
                    "检测到多于 " + MAX_COLS + " 栏，判定不可靠，按单栏输出");
        }
        int nCols = merged.size();

        // ---- 2. 行投影 → 行带（带之间的细缝按高度比例合并，把降部并回行里）
        int minRowInk = Math.max(2, (int) Math.round(regionW * MIN_ROW_INK));
        List<int[]> raw = new ArrayList<>();
        int runStart = -1;
        int lastInk = -1;
        for (int y = ry0; y < ry1; y++) {
            int rowInk = 0;
            int row = y * work.width;
            for (int x = rx0; x < rx1; x++) {
                if (ink[row + x] != 0) rowInk++;
            }
            if (rowInk >= minRowInk) {
                if (runStart < 0) runStart = y;
                lastInk = y;
            } else if (runStart >= 0) {
                raw.add(new int[]{runStart, lastInk + 1});
                runStart = -1;
            }
        }
        if (runStart >= 0) raw.add(new int[]{runStart, lastInk + 1});

        if (System.getProperty("pagedesk.debug.layout") != null) {
            StringBuilder rb = new StringBuilder();
            for (int[] b : raw) rb.append(b[0]).append('-').append(b[1]).append(' ');
            System.err.println("[layout] raw=" + rb);
        }

        List<int[]> bands = new ArrayList<>();
        for (int[] b : raw) {
            if (!bands.isEmpty()) {
                int[] prev = bands.get(bands.size() - 1);
                int gap = b[0] - prev[1];
                int taller = Math.max(prev[1] - prev[0], b[1] - b[0]);
                int gapLimit = Math.min(MAX_BAND_GAP,
                        Math.max(3, (int) Math.round(taller * BAND_MERGE)));
                // 1~3 px 的碎带基本都是降部/标点，宽松一点并回上一行
                if (b[1] - b[0] <= 3) gapLimit = Math.max(gapLimit, 7);
                if (gap <= gapLimit) {
                    prev[1] = b[1];
                    continue;
                }
            }
            bands.add(new int[]{b[0], b[1]});
        }
        if (bands.isEmpty()) {
            return new Result(1, false, List.of(), List.of(), blocks, "没有文字行");
        }
        if (System.getProperty("pagedesk.debug.layout") != null) {
            System.err.println("[layout] work=" + work.width + "x" + work.height
                    + " k=" + k + " paper=" + paper + " thr=" + thr
                    + " minRowInk=" + minRowInk + " cols=" + nCols + " gaps=" + gaps.size()
                    + " rawBands=" + raw.size() + " bands=" + bands.size()
                    + " photoTiles=" + countTrue(tilePhoto) + " blocks=" + blocks.size());
        }

        // ---- 3. 每一带：先看它在栏缝里有没有墨（有墨=真跨栏），没有就按栏切开
        List<Line> lines = new ArrayList<>();
        List<List<Line>> colLines = new ArrayList<>();
        List<Box> bandBlocks = new ArrayList<>();
        int[][] colBox = new int[nCols][4];
        for (int i = 0; i < nCols; i++) {
            colLines.add(new ArrayList<>());
            colBox[i][0] = Integer.MAX_VALUE;
            colBox[i][1] = Integer.MAX_VALUE;
            colBox[i][2] = -1;
            colBox[i][3] = -1;
        }

        for (int[] band : bands) {
            boolean spans = false;
            for (int[] g : gaps) {
                int inkInGap = 0;
                for (int y = band[0]; y < band[1]; y++) {
                    int row = y * work.width;
                    for (int x = rx0 + g[0]; x < rx0 + g[1]; x++) {
                        if (ink[row + x] != 0) inkInGap++;
                    }
                }
                // 平均每行在缝里有 1 个像素以上，就算这条线真的穿过了缝
                if (inkInGap > (band[1] - band[0])) {
                    spans = true;
                    break;
                }
            }
            if (spans) {
                int bx0 = Integer.MAX_VALUE;
                int bx1 = -1;
                for (int y = band[0]; y < band[1]; y++) {
                    int row = y * work.width;
                    for (int x = rx0; x < rx1; x++) {
                        if (ink[row + x] != 0) {
                            bx0 = Math.min(bx0, x);
                            bx1 = Math.max(bx1, x);
                        }
                    }
                }
                if (bx1 < 0) continue;
                // 又高又宽的行带不是文字行，是插图/色块被当成一条带（文字行高度只有版心 2~3%）
                if (band[1] - band[0] >= regionH * IMAGE_MIN_H
                        && bx1 - bx0 >= regionW * 0.08) {
                    bandBlocks.add(new Box(bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k));
                    continue;
                }
                lines.add(new Line(-1, "span", bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k));
                continue;
            }
            for (int c = 0; c < nCols; c++) {
                int cx0 = rx0 + merged.get(c)[0];
                int cx1 = rx0 + merged.get(c)[1];
                int bx0 = Integer.MAX_VALUE;
                int bx1 = -1;
                for (int y = band[0]; y < band[1]; y++) {
                    int row = y * work.width;
                    for (int x = cx0; x < cx1; x++) {
                        if (ink[row + x] != 0) {
                            bx0 = Math.min(bx0, x);
                            bx1 = Math.max(bx1, x);
                        }
                    }
                }
                if (bx1 < 0) continue; // 这一栏在这条带上没有字
                if (band[1] - band[0] >= regionH * IMAGE_MIN_H
                        && bx1 - bx0 >= regionW * 0.08) {
                    bandBlocks.add(new Box(bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k));
                    continue;
                }
                Line ln = new Line(c, kindOf(ink, work.width, bx0, band[0], bx1 + 1, band[1], regionH),
                        bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k);
                lines.add(ln);
                colLines.get(c).add(ln);
                colBox[c][0] = Math.min(colBox[c][0], bx0);
                colBox[c][1] = Math.min(colBox[c][1], band[0]);
                colBox[c][2] = Math.max(colBox[c][2], bx1 + 1);
                colBox[c][3] = Math.max(colBox[c][3], band[1]);
            }
        }

        // ---- 4. 组装：栏按阅读顺序编号，多栏要站得住脚（每栏至少 2 行）
        List<Box> allBlocks = new ArrayList<>(blocks);
        for (Box b : bandBlocks) {
            if (!overlapsHalf(b, blocks)) allBlocks.add(b);
        }
        List<Column> out = new ArrayList<>();
        int[] order = rtl ? reversed(nCols) : ascending(nCols);
        int idx = 0;
        for (int i : order) {
            int[] b = colBox[i];
            if (b[2] < 0) continue;
            out.add(new Column(idx++, new Box(b[0] * k, b[1] * k, b[2] * k, b[3] * k),
                    colLines.get(i)));
        }
        // 结构性细条不是文字栏：书脊折痕/装订胶带/扫描边缘经纠斜后是一条窄长黑带，
        // 宽度不到版心 4% 却被当成"一栏"，每行都被它截断。整段剔除，并抹掉它的墨迹，
        // 让后面的单栏回退量到完整的行宽。
        for (int i = out.size() - 1; i >= 0; i--) {
            Column c = out.get(i);
            if (c.box().x1() - c.box().x0() >= regionW * 0.04) continue;
            for (Line l : c.lines()) {
                clearInk(ink, work.width, l, k, rx0, ry0);
            }
            lines.removeAll(c.lines());
            out.remove(i);
        }
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).index() != i) out.set(i, new Column(i, out.get(i).box(), out.get(i).lines()));
        }
        boolean multi = out.size() >= 2;
        if (multi) {
            for (Column c : out) {
                if (c.lines().size() < 2) {
                    multi = false;
                    break;
                }
            }
        }
        if (!multi) {
            // 单栏回归：前面按"疑似多栏"切出来的行会在假栏缝处被截断，
            // 这里按整幅版心重新量每个行带的左右边界，行宽才是完整的。
            List<Line> single = new ArrayList<>(bands.size());
            for (int[] band : bands) {
                int bx0 = Integer.MAX_VALUE;
                int bx1 = -1;
                for (int y = band[0]; y < band[1]; y++) {
                    int row = y * work.width;
                    for (int x = rx0; x < rx1; x++) {
                        if (ink[row + x] != 0) {
                            bx0 = Math.min(bx0, x);
                            bx1 = Math.max(bx1, x);
                        }
                    }
                }
                if (bx1 < 0) continue;
                single.add(new Line(0, "text", bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k));
            }
            return new Result(1, false, List.of(), single, allBlocks,
                    out.size() > 1 ? "栏位分界不明显，按单栏输出" : "单栏");
        }
        return new Result(out.size(), true, out, lines, allBlocks, out.size() + " 栏");
    }

    /**
     * 块类判定：整块墨迹占比很高（照片、灰度插图、色块）且够高，就不是文字行。
     * 文字行即使密排，笔画也只占外框的 20%~45%。
     */
    private static String kindOf(byte[] ink, int width, int x0, int y0, int x1, int y1,
                                 int regionH) {
        long area = (long) (x1 - x0) * (y1 - y0);
        if (area <= 0) return "text";
        long dark = 0;
        for (int y = y0; y < y1; y++) {
            int row = y * width;
            for (int x = x0; x < x1; x++) {
                if (ink[row + x] != 0) dark++;
            }
        }
        double density = (double) dark / area;
        if (density >= IMAGE_DENSITY && (y1 - y0) >= regionH * IMAGE_MIN_H) return "image";
        return "text";
    }

    private static int countTrue(boolean[] a) {
        int n = 0;
        for (boolean b : a) {
            if (b) n++;
        }
        return n;
    }

    /** b 是否有一半以上面积落在已有图块里（同一条带的两种判法，只保留一份）。 */
    private static boolean overlapsHalf(Box b, List<Box> others) {
        long area = (long) (b.x1() - b.x0()) * (b.y1() - b.y0());
        if (area <= 0) return true;
        for (Box o : others) {
            int ix = Math.min(b.x1(), o.x1()) - Math.max(b.x0(), o.x0());
            int iy = Math.min(b.y1(), o.y1()) - Math.max(b.y0(), o.y0());
            if (ix <= 0 || iy <= 0) continue;
            if ((long) ix * iy >= area / 2) return true;
        }
        return false;
    }

    /** 抹掉一条行带（输出图坐标）在工作图里的墨迹。 */
    private static void clearInk(byte[] ink, int width, Line l, int k, int rx0, int ry0) {
        int x0 = Math.max(rx0, l.x0() / k);
        int x1 = l.x1() / k;
        int y0 = Math.max(ry0, l.y0() / k);
        int y1 = l.y1() / k;
        for (int y = y0; y < y1; y++) {
            int row = y * width;
            for (int x = x0; x <= x1 && x < width; x++) ink[row + x] = 0;
        }
    }

    /** 3×3 均值平滑（可分离），压掉扫描噪点又不糊掉 1200 宽下的笔画。 */
    private static GrayImage boxBlur3(GrayImage img) {
        int w = img.width;
        int h = img.height;
        byte[] src = img.data;
        byte[] tmp = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - 1);
                int x1 = Math.min(w - 1, x + 1);
                int sum = 0;
                for (int i = x0; i <= x1; i++) sum += src[row + i] & 0xFF;
                tmp[row + x] = (byte) (sum / (x1 - x0 + 1));
            }
        }
        byte[] out = new byte[w * h];
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                int y0 = Math.max(0, y - 1);
                int y1 = Math.min(h - 1, y + 1);
                int sum = 0;
                for (int j = y0; j <= y1; j++) sum += tmp[j * w + x] & 0xFF;
                out[y * w + x] = (byte) (sum / (y1 - y0 + 1));
            }
        }
        return new GrayImage(w, h, out);
    }

    /** 可分离的 (2R+1)×(2R+1) 最大值滤波（取局部底色）：先横后竖，各一遍滑窗。 */
    private static int[] maxFilter(GrayImage img, int r) {
        int w = img.width;
        int h = img.height;
        byte[] src = img.data;
        byte[] tmp = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(w - 1, x + r);
                int m = 0;
                for (int i = x0; i <= x1; i++) {
                    int v = src[row + i] & 0xFF;
                    if (v > m) m = v;
                }
                tmp[row + x] = (byte) m;
            }
        }
        int[] out = new int[w * h];
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                int y0 = Math.max(0, y - r);
                int y1 = Math.min(h - 1, y + r);
                int m = 0;
                for (int j = y0; j <= y1; j++) {
                    int v = tmp[j * w + x] & 0xFF;
                    if (v > m) m = v;
                }
                out[y * w + x] = m;
            }
        }
        return out;
    }

    /** 把相邻的照片块连成一片，输出它们的合并外框（输出图坐标）。 */
    private static List<Box> photoBlocks(boolean[] tilePhoto, int tw, int tH, int regionW,
                                         int regionH, int k, int rx0, int ry0) {
        List<Box> out = new ArrayList<>();
        boolean[] seen = new boolean[tw * tH];
        int[] queue = new int[tw * tH];
        for (int i = 0; i < tw * tH; i++) {
            if (!tilePhoto[i] || seen[i]) continue;
            int head = 0;
            int tail = 0;
            queue[tail++] = i;
            seen[i] = true;
            int x0 = i % tw;
            int x1 = x0;
            int y0 = i / tw;
            int y1 = y0;
            int count = 0;
            while (head < tail) {
                int cur = queue[head++];
                count++;
                int cx = cur % tw;
                int cy = cur / tw;
                x0 = Math.min(x0, cx);
                x1 = Math.max(x1, cx);
                y0 = Math.min(y0, cy);
                y1 = Math.max(y1, cy);
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = cx + dx;
                        int ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= tw || ny >= tH) continue;
                        int ni = ny * tw + nx;
                        if (seen[ni] || !tilePhoto[ni]) continue;
                        seen[ni] = true;
                        queue[tail++] = ni;
                    }
                }
            }
            // 太小的连片（几十像素的深色污点/表格底纹）不当插图
            if (count < 4) continue;
            int bx0 = rx0 + x0 * TILE;
            int by0 = ry0 + y0 * TILE;
            int bx1 = Math.min(rx0 + regionW, rx0 + (x1 + 1) * TILE);
            int by1 = Math.min(ry0 + regionH, ry0 + (y1 + 1) * TILE);
            out.add(new Box(bx0 * k, by0 * k, bx1 * k, by1 * k));
        }
        return out;
    }

    private static int[] ascending(int n) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) a[i] = i;
        return a;
    }

    private static int[] reversed(int n) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) a[i] = n - 1 - i;
        return a;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static int percentile(int[] hist, int total, double p) {
        long want = (long) Math.max(1, (long) (total * p));
        long acc = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= want) return v;
        }
        return 255;
    }

    /** 区域内的大津阈值（不要用全页的，页边白框会把阈值拉偏）。 */
    private static int otsu(int[] hist, int total) {
        double sum = 0;
        for (int v = 0; v < 256; v++) sum += (double) v * hist[v];
        double sumB = 0;
        long wB = 0;
        double best = -1;
        int bestT = 0;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) continue;
            long wF = total - wB;
            if (wF == 0) break;
            sumB += (double) t * hist[t];
            double mB = sumB / wB;
            double mF = (sum - sumB) / wF;
            double between = (double) wB * wF * (mB - mF) * (mB - mF);
            if (between > best) {
                best = between;
                bestT = t;
            }
        }
        return bestT;
    }
}
