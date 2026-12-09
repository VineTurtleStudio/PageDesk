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

    /** col=-1 表示整行真跨栏（表格线/通栏标题），不参与栏内顺序。
     *  kind：text=文字行，image=图像块（整块暗、没字形），span=跨栏块，
     *  header/footer=页眉页脚（贴版心上下沿、与正文隔着一大段空白）。
     *  indent 是相对本栏左边的缩进（段落首行缩进就靠它），align 是 left/center/right，
     *  cells 是这一行内部的大空白段数 +1：≥2 说明是"制表位/分栏表格"的一行（目录、
     *  参数表、双语对照），下游要按格切而不是当一句连读。 */
    public record Line(int col, String kind, int x0, int y0, int x1, int y1,
                       int indent, String align, int cells) {

        public boolean span() {
            return col < 0;
        }

        public int h() {
            return y1 - y0;
        }
    }

    /** 段：同一栏内连续、行距与字号一致的若干文字行。下游按段拼 OCR，不再按行硬拼。 */
    public record Para(int col, int x0, int y0, int x1, int y1, int lines, int indent) {
    }

    /** 一页的版面结构。坐标全部在输出图的像素空间里（和 OCR 框同一套坐标）。 */
    public record Result(int columns, boolean multi, List<Column> cols, List<Line> lines,
                         List<Box> blocks, List<Para> paras, List<Box> header, List<Box> footer,
                         String note) {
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
    /** 高度超过正文行高这么多倍的"行"可疑：可能是 90° 旋转的文字块（画册职员表、
     *  竖排诗词、书脊文字），也可能是大标题/标志。先按竖切验一下，验不过就原样留着。 */
    private static final double ROT_TALL = 2.2;
    /** 旋转块至少要占版心宽度这么多：太小的一片（页码、装饰角）不值得试切。
     *  真正把关的是 rotSplit 里的"条宽一致 + 行距一致"，宽度门槛只负责省算力。 */
    private static final double ROT_MIN_W = 0.04;
    /** 栏缝最窄宽度（页宽比例），再窄就当成字间空隙而不是栏目分界。 */
    private static final double MIN_GAP = 0.02;
    /** 栏缝内允许的墨迹（占整页高度的比例）。 */
    private static final double GAP_INK = 0.015;
    /** 单栏最小宽度，太窄的碎片并到邻栏。 */
    private static final double MIN_COL = 0.10;
    /** 超过这么多栏就认为判定不可靠，退回单栏。 */
    private static final int MAX_COLS = 4;
    /** 行内"格"判据：一行里连续空白超过栏宽的这个比例，就当制表位/表格列分界。 */
    private static final double CELL_GAP = 0.08;
    /** 一段最多这么多行；超过就断开，避免目录/索引这种"每行一个条目"的页被拼成一整段。 */
    private static final int PARA_MAX_LINES = 6;
    /** 局部纸面基线的统计块尺寸（分析尺度像素）。 */
    private static final int TILE = 32;
    /** 比局部纸色暗这么多才算墨迹。 */
    private static final int INK_DELTA = 40;
    /** 局部底色最小值滤波半径（窗 = 2R+1），要大于字笔画半宽。 */
    private static final int MIN_FILTER_R = 12;
    /** 比局部底色暗这么多才算墨迹。 */
    private static final int INK_CONTRAST = 32;
    /** 块内墨迹占比超过这个才算图像块而不是文字行。 */
    private static final double IMAGE_DENSITY = 0.55;
    /** 页眉/页脚的活动范围：版心上下各这个比例以内。 */
    private static final double HF_BAND = 0.12;
    /** 页眉页脚与正文之间至少要有"中位行距"的这么多倍空白，才算独立于正文。 */
    private static final double HF_GAP_FACTOR = 1.5;
    /** 页眉页脚的行宽不到栏宽的这个比例（书眉、页码都只有几个字）。 */
    private static final double HF_MAX_WIDTH = 0.6;
    /** 页眉页脚的行高不超过正文行高中位数的这个倍数（大标题不能算书眉）。 */
    private static final double HF_MAX_HEIGHT = 1.2;
    /** 段落断开：行距超过中位行距的这个倍数，或字号差得太多，或缩进跳变。 */
    private static final double PARA_GAP_FACTOR = 1.35;
    /** 缩进跳变超过这个比例（相对栏宽）就从新段落开始。 */
    private static final double PARA_INDENT_JUMP = 0.03;
    /** 居中/右对齐判据：两侧留白都超过栏宽的这个比例才算不贴边。 */
    private static final double ALIGN_SLACK = 0.06;
    /** 贴右边（留白小于这个比例）算右对齐。 */
    private static final double ALIGN_TIGHT = 0.02;
    /** 图块合并：两块之间的空隙小于这个比例（按 TILE 折算）就并成一块插图区。 */
    private static final double MERGE_GAP_TILES = 1.5;
    /** 图块合并时，两块在另一轴上至少要重叠这么多（占较窄一边的比例），否则是两个并排的图。 */
    private static final double MERGE_OVERLAP = 0.5;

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
        int cellGap = Math.max(8, (int) Math.round(regionW * CELL_GAP));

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
            return new Result(1, false, List.of(), List.of(), blocks, List.of(), List.of(), List.of(),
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
            if (System.getProperty("pagedesk.debug.layout") != null) {
                int inkCount = 0;
                for (byte b : ink) if (b != 0) inkCount++;
                System.err.println("[layout] 没有文字行 work=" + work.width + "x" + work.height
                        + " k=" + k + " paper=" + paper + " thr=" + thr
                        + " minRowInk=" + minRowInk + " inkPixels=" + inkCount
                        + " photoTiles=" + countTrue(tilePhoto) + " region="
                        + rx0 + "," + ry0 + "," + regionW + "x" + regionH);
            }
            return new Result(1, false, List.of(), List.of(), blocks, List.of(), List.of(), List.of(),
                    "没有文字行");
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
                lines.add(new Line(-1, "span", bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k,
                        0, "left", 1));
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
                Line ln = new Line(c, kindOf(ink, work.width, bx0, band[0], bx1 + 1, band[1]),
                        bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k, 0, "left",
                        countCells(ink, work.width, bx0, band[0], bx1 + 1, band[1], cellGap));
                lines.add(ln);
                colLines.get(c).add(ln);
                colBox[c][0] = Math.min(colBox[c][0], bx0);
                colBox[c][1] = Math.min(colBox[c][1], band[0]);
                colBox[c][2] = Math.max(colBox[c][2], bx1 + 1);
                colBox[c][3] = Math.max(colBox[c][3], band[1]);
            }
        }

        // ---- 4. 组装：栏按阅读顺序编号，多栏要站得住脚（每栏至少 2 行）
        List<Box> allBlocks = blocks;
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
                single.add(new Line(0, "text", bx0 * k, band[0] * k, (bx1 + 1) * k, band[1] * k,
                        0, "left",
                        countCells(ink, work.width, bx0, band[0], bx1 + 1, band[1], cellGap)));
            }
            return finish(single, List.of(), allBlocks, rx0, ry0, regionW, regionH, k,
                    out.size() > 1 ? "栏位分界不明显，按单栏输出" : "单栏",
                    ink, work.width);
        }
        return finish(lines, out, allBlocks, rx0, ry0, regionW, regionH, k, out.size() + " 栏",
                ink, work.width);
    }

    /**
     * 收尾：把"栏 + 行"的几何补成下游拼版真正需要的样子，不改动栏/行的切割本身。
     *
     * 1. 页眉/页脚：贴版心上下沿、又和正文隔着一大段空白的行单独拎出来。页码如果混在
     *    正文里，下游按行拼接时会把它当成段落最后一句；而且它会把整栏的下边界拉长。
     * 2. 栏体按正文行重算：用行框的并集当栏框，页脚、页边墨迹不会再拉长栏。
     * 3. 缩进与对齐：相对本栏左边算缩进，两侧留白都大的是居中标题，贴右的是右对齐。
     * 4. 段落：同栏内连续、行距与字号一致的行并成段——OCR 按段拼比按行拼准确得多。
     * 5. 图块合并：示意图常被切成好几片，空隙小且中间没夹文字的就并成一个插图区。
     */
    private static Result finish(List<Line> all, List<Column> cols, List<Box> blocks,
                                 int rx0, int ry0, int regionW, int regionH, int k, String note,
                                 byte[] ink, int inkWidth) {
        int top = ry0 * k;
        int bottom = (ry0 + regionH) * k;
        int bodyH = Math.max(1, bottom - top);

        // 页眉页脚要拿正文行高当尺子，旋转块也得拿它当尺子，所以先量一次正文行高。
        List<Line> probe = new ArrayList<>(all.size());
        for (Line l : all) {
            if ("text".equals(l.kind()) && !noise(l, bodyH)) probe.add(l);
        }
        int probeH = medianHeight(probe);

        // 90° 旋转的文字块（画册职员表、竖排诗行、书脊字）：横向连成一片、竖向有空缝。
        // 只在"比正文行高得多、又几乎占满版心宽"的行上试切，切不动就原样留着 ——
        // 大标题、标志横带也是又高又宽，靠"竖条数量/条宽像行高"把它们挡在门外。
        java.util.IdentityHashMap<Line, List<Line>> rot = new java.util.IdentityHashMap<>();
        if (probeH > 0) {
            int areaW = regionW * k;
            for (Line l : probe) {
                if (l.h() < probeH * ROT_TALL || l.x1() - l.x0() < areaW * ROT_MIN_W) continue;
                List<Line> parts = rotSplit(l, ink, inkWidth, k, rx0, ry0, probeH);
                if (parts != null) rot.put(l, parts);
            }
        }

        // 页码、装订孔、扫描污点常常只亮出 1~2 像素高的碎片带，判类会落到 image（密而小）。
        // 这种碎片既不是行也不是插图，留着只会把栏框往下拉长，先丢掉。
        List<Line> src = refine(all, rot, bodyH);

        List<List<Line>> perCol = new ArrayList<>();
        if (cols.isEmpty()) {
            perCol.add(src);
        } else {
            for (Column c : cols) perCol.add(refine(c.lines(), rot, bodyH));
        }
        int medGap = clamp(medianGap(perCol, bodyH), 3, Math.max(4, bodyH / 5));

        List<Line> hLines = new ArrayList<>();
        List<Line> fLines = new ArrayList<>();
        List<Line> text = new ArrayList<>();
        for (List<Line> ls : perCol) {
            for (Line l : ls) {
                if ("text".equals(l.kind())) text.add(l);
            }
        }
        int medH = medianHeight(text);
        if (text.size() >= 4) {
            for (Line l : text) {
                // 页眉页脚还有两个特征：比正文行短（页码、书眉只有几个字），字号也不会更大。
                // 只看"位置 + 大空白"会把章首页的大标题当成页眉，加上这两条就稳了。
                Box cbox = cols.isEmpty() ? null : boxOf(cols, l.col());
                int colW = cbox != null ? cbox.x1() - cbox.x0() : regionW * k;
                boolean narrow = l.x1() - l.x0() < colW * HF_MAX_WIDTH;
                boolean small = l.h() <= medH * HF_MAX_HEIGHT;
                if (!narrow || !small) continue;
                if (l.y1() <= top + bodyH * HF_BAND) {
                    Line next = nearest(text, l, true);
                    if (next != null && next.y0() - l.y1() > medGap * HF_GAP_FACTOR) hLines.add(l);
                } else if (l.y0() >= bottom - bodyH * HF_BAND) {
                    Line prev = nearest(text, l, false);
                    if (prev != null && l.y0() - prev.y1() > medGap * HF_GAP_FACTOR) fLines.add(l);
                }
            }
        }
        // 剥掉页眉页脚后正文不足 3 行：这页本来就是封面/章首页，别动
        if (text.size() - hLines.size() - fLines.size() < 3) {
            hLines.clear();
            fLines.clear();
        }

        // 栏框按正文行重算（页脚不再把整栏拉到底）
        List<Column> outCols = new ArrayList<>();
        if (!cols.isEmpty()) {
            for (Column c : cols) {
                List<Line> ls = new ArrayList<>();
                for (Line l : refine(c.lines(), rot, bodyH)) {
                    if (!has(hLines, l) && !has(fLines, l)) ls.add(l);
                }
                if (ls.isEmpty()) continue;
                outCols.add(new Column(outCols.size(), union(ls), ls));
            }
        }
        Box single = null;
        if (outCols.isEmpty()) {
            List<Line> ls = new ArrayList<>();
            for (Line l : src) {
                if ("text".equals(l.kind()) && !has(hLines, l) && !has(fLines, l)) ls.add(l);
            }
            single = ls.isEmpty() ? new Box(0, 0, 1, 1) : union(ls);
        }

        // 逐行补缩进/对齐（页眉页脚不参与对齐判断，统一 left）
        // 结构性细条被剔掉后，栏的编号会变，所以行的 col 按"它落在哪个新栏里"重算，
        // 不能沿用切割阶段的旧编号。
        List<Line> out = new ArrayList<>(src.size());
        for (Line l : src) {
            String kind = l.kind();
            if (has(hLines, l)) kind = "header";
            else if (has(fLines, l)) kind = "footer";
            int col = ("header".equals(kind) || "footer".equals(kind)) ? -1
                    : (cols.isEmpty() ? 0 : ownerCol(outCols, l, l.col()));
            Box cb = cols.isEmpty() ? single : boxOf(outCols, col);
            int indent = 0;
            String align = "left";
            if ("text".equals(kind) && cb != null) {
                int width = Math.max(1, cb.x1() - cb.x0());
                indent = Math.max(0, l.x0() - cb.x0());
                int rightGap = Math.max(0, cb.x1() - l.x1());
                if (indent >= width * ALIGN_SLACK && rightGap <= width * ALIGN_TIGHT) {
                    align = "right";
                } else if (indent >= width * ALIGN_SLACK && rightGap >= width * ALIGN_SLACK) {
                    align = "center";
                }
            }
            out.add(new Line(col, kind, l.x0(), l.y0(), l.x1(), l.y1(), indent, align, l.cells()));
        }

        // 段落：按栏收，再按"行距/字号/缩进"断段
        List<Para> paras = new ArrayList<>();
        if (outCols.isEmpty()) {
            paras.addAll(paragraphs(bodyText(out, 0), medGap, single));
        } else {
            for (Column c : outCols) {
                paras.addAll(paragraphs(bodyText(out, c.index()), medGap, c.box()));
            }
        }

        List<Box> merged = mergeBlocks(blocks, out, k);
        return new Result(outCols.isEmpty() ? 1 : outCols.size(), !outCols.isEmpty(),
                outCols, out, merged, paras,
                boxesOf(hLines), boxesOf(fLines), note);
    }

    /** 过一遍"碎片带丢弃 + 旋转块展开"，栏/行/输出三处都走这一条路，避免彼此不一致。 */
    private static List<Line> refine(List<Line> ls, java.util.IdentityHashMap<Line, List<Line>> rot,
                                     int bodyH) {
        List<Line> out = new ArrayList<>(ls.size());
        for (Line l : ls) {
            if (noise(l, bodyH)) continue;
            List<Line> parts = rot.get(l);
            if (parts == null) out.add(l);
            else out.addAll(parts);
        }
        return out;
    }

    /**
     * 把"又高又宽、竖向有空缝"的行改判成若干 vtext 行（每一条竖带 = 一段 90° 旋转的文字行）。
     *
     * 判据是"条宽像行高、条数像行数"：25×25 局部底色让字形在分析图上只剩几像素，
     * 一行旋转字横过来就是一条与字高同宽的竖带，带间空缝则是行距。
     * 花纹、边框、标志横带的条宽要么远小于字高（细纹），要么远大于字高（整块图形），
     * 都会被这两条挡掉，所以切不动时返回 null、原样保留。
     */
    private static List<Line> rotSplit(Line l, byte[] ink, int width, int k,
                                       int rx0, int ry0, int medH) {
        int hw = Math.max(1, ink.length / width);
        int x0 = clamp(l.x0() / k - rx0, 0, width - 1);
        int x1 = clamp(l.x1() / k - rx0, x0 + 1, width);
        int y0 = clamp(l.y0() / k - ry0, 0, hw - 1);
        int y1 = clamp(l.y1() / k - ry0, y0 + 1, hw);
        int n = x1 - x0;
        boolean[] any = new boolean[n];
        int rows = Math.max(1, y1 - y0);
        int[] inkRows = new int[n];
        for (int x = x0; x < x1; x++) {
            int cnt = 0;
            for (int y = y0; y < y1; y++) {
                if (ink[y * width + x] != 0) cnt++;
            }
            inkRows[x - x0] = cnt;
            any[x - x0] = cnt >= rows * 0.15; // 一条竖带里字形是断续的，2~3 成就够
        }
        // 竖带按连续的有墨列切；近似行的空缝能吞掉字间空隙
        List<int[]> runs = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= n; i++) {
            boolean on = i < n && any[i];
            if (on && start < 0) start = i;
            if (!on && start >= 0) {
                if (i - start >= (int) Math.max(1.5, 1.5 * k)) runs.add(new int[]{start, i});
                start = -1;
            }
        }
        if (runs.size() < 4 || runs.size() > 64) {
            if (debugRot()) System.err.println("[rot] runs=" + runs.size());
            return null;
        }

        int[] widths = new int[runs.size()];
        for (int i = 0; i < runs.size(); i++) widths[i] = (runs.get(i)[1] - runs.get(i)[0]) * k;
        int medW = medianOf(widths);
        // 旋转一行字的"高度"就是字高：条宽应为 0.35~2.4 倍正文行高
        if (medW < medH * 0.35 || medW > medH * 2.4) return null;
        // 排版的行是等距的：条宽一致、空缝一致。标志字（DEMON LORD 这种）条宽随字母变，
        // 字距更没规律——就是靠这两条把"大标志"和"旋转的文字块"分开的。
        int minW = widths[0];
        int maxW = widths[0];
        for (int w : widths) {
            minW = Math.min(minW, w);
            maxW = Math.max(maxW, w);
        }
        if (minW < medW * 0.7 || maxW > medW * 1.35) return null;

        int[] gaps = new int[runs.size() - 1];
        int gapSum = 0;
        for (int i = 0; i < gaps.length; i++) {
            gaps[i] = (runs.get(i + 1)[0] - runs.get(i)[1]) * k;
            gapSum += gaps[i];
        }
        int medGapW = medianOf(gaps);
        // 行距应当和行高同量级：太窄说明是同一行的字间空隙（笔画被切成多条），
        // 太宽说明根本不是连续的行
        if (medGapW < medW * 0.1 || medGapW > medW * 1.8) return null;
        int within = 0;
        for (int g : gaps) {
            if (Math.abs(g - medGapW) <= medGapW * 0.45) within++;
        }
        if (within < gaps.length * (gaps.length <= 4 ? 0.75 : 0.8)) return null;
        // 条数还得和"这一块能排下多少行"对得上：条宽 × 条数 ≈ 块宽，差太多说明不是文字
        int span = 0;
        for (int w : widths) span += w;
        int boxW = l.x1() - l.x0();
        if (span < boxW * 0.3) {
            if (debugRot()) System.err.println("[rot] runs=" + runs.size() + " medW=" + medW
                    + " medH=" + medH + " medGap=" + medGapW + " span=" + span
                    + " boxW=" + boxW + " minW=" + minW + " maxW=" + maxW);
            return null;
        }

        List<Line> parts = new ArrayList<>(runs.size());
        for (int[] r : runs) {
            int sx = (rx0 + x0 + r[0]) * k;
            int ex = (rx0 + x0 + r[1]) * k;
            parts.add(new Line(l.col(), "vtext", sx, l.y0(), ex, l.y1(), 0, "left",
                    runs.size()));
        }
        return parts;
    }

    private static boolean debugRot() {
        return System.getProperty("pagedesk.debug.rot") != null;
    }

    /** 中位数（偶数取中间两数均值）；空数组返回 0。 */
    private static int medianOf(int[] a) {
        if (a.length == 0) return 0;
        int[] b = a.clone();
        java.util.Arrays.sort(b);
        return b.length % 2 == 1 ? b[b.length / 2]
                : (b[b.length / 2 - 1] + b[b.length / 2]) / 2;
    }

    /** 碎片带：页码、装订孔、污点在降采样后只剩几像素高的残片，既不是行也不是图。
     *  image 类的要求更松一点——真正的插图/图表都比这高得多，1~2px 高的只可能是行线、
     *  页边阴影或被阈值啃掉大半的页码。 */
    private static boolean noise(Line l, int bodyH) {
        if ("text".equals(l.kind())) return l.h() <= 3;
        if (!"image".equals(l.kind())) return false;
        return l.h() <= Math.max(6, (int) Math.round(bodyH * 0.015));
    }

    /** 同一栏内、正文、按 y 排序的行。 */
    private static List<Line> bodyText(List<Line> lines, int col) {
        List<Line> out = new ArrayList<>();
        for (Line l : lines) {
            if ("text".equals(l.kind()) && l.col() == col) out.add(l);
        }
        out.sort((a, b) -> Integer.compare(a.y0(), b.y0()));
        return out;
    }

    private static List<Para> paragraphs(List<Line> ls, int medGap, Box cb) {
        List<Para> out = new ArrayList<>();
        List<Line> group = new ArrayList<>();
        int colW = cb == null ? 1 : Math.max(1, cb.x1() - cb.x0());
        for (Line cur : ls) {
            if (!group.isEmpty()) {
                Line prev = group.get(group.size() - 1);
                int gap = cur.y0() - prev.y1();
                int hPrev = Math.max(1, prev.h());
                int hCur = Math.max(1, cur.h());
                // 首行缩进（约 0.6 个字高）是中文段落最可靠的断点；行距变宽、字号跳变同理。
                // 另外：上一行明显没排满（行末留白 ≥15% 栏宽）且下一行顶格，也是断段；
                // 有格的一行（目录/参数表）单独成段；一段超过 PARA_MAX_LINES 行就强制断开。
                boolean brk = gap > medGap * PARA_GAP_FACTOR
                        || Math.max(hPrev, hCur) > Math.min(hPrev, hCur) * 1.45
                        || cur.indent() - prev.indent() > Math.max(6, (int) (hPrev * 0.6))
                        || prev.cells() >= 2 || cur.cells() >= 2
                        || group.size() >= PARA_MAX_LINES
                        || (cb != null && prev.x1() < cb.x1() - colW * 0.15
                        && cur.indent() <= prev.indent());
                if (brk) {
                    out.add(paraOf(group));
                    group = new ArrayList<>();
                }
            }
            group.add(cur);
        }
        if (!group.isEmpty()) out.add(paraOf(group));
        return out;
    }

    /**
     * 一行里有多少"格"：连续空白超过 gapMin 像素就把左右当成两格。
     * 目录的条目、参数表、双语对照都是这种"一条一行、中间留大空"的行，
     * 下游要按格切，不能当一句话连读。
     */
    private static int countCells(byte[] ink, int width, int x0, int y0, int x1, int y1,
                                  int gapMin) {
        int cells = 1;
        int run = 0;
        for (int x = x0; x < x1; x++) {
            boolean any = false;
            for (int y = y0; y < y1; y++) {
                if (ink[y * width + x] != 0) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                run++;
            } else {
                if (run >= gapMin) cells++;
                run = 0;
            }
        }
        return cells;
    }

    private static Para paraOf(List<Line> ls) {
        Box b = union(ls);
        return new Para(ls.get(0).col(), b.x0(), b.y0(), b.x1(), b.y1(), ls.size(),
                ls.get(0).indent());
    }

    /** 行距中位数：同栏相邻正文行的空隙（重叠的不算）。 */
    private static int medianGap(List<List<Line>> perCol, int bodyH) {
        List<Integer> gaps = new ArrayList<>();
        for (List<Line> ls : perCol) {
            List<Line> t = new ArrayList<>();
            for (Line l : ls) {
                if ("text".equals(l.kind())) t.add(l);
            }
            t.sort((a, b) -> Integer.compare(a.y0(), b.y0()));
            for (int i = 1; i < t.size(); i++) {
                int gap = t.get(i).y0() - t.get(i - 1).y1();
                if (gap >= 0) gaps.add(gap);
            }
        }
        if (gaps.isEmpty()) return Math.max(4, (int) Math.round(bodyH * 0.02));
        gaps.sort(null);
        return gaps.get(gaps.size() / 2);
    }

    /** 正文行高的中位数（页眉页脚要"比正文小"才成立）。 */
    private static int medianHeight(List<Line> text) {
        List<Integer> hs = new ArrayList<>();
        for (Line l : text) hs.add(l.h());
        if (hs.isEmpty()) return 1;
        hs.sort(null);
        return Math.max(1, hs.get(hs.size() / 2));
    }

    /** 全页里紧挨着 l 的下/上一行（与栏无关，用来判断"隔着一大段空白"）。 */
    private static Line nearest(List<Line> all, Line l, boolean below) {
        Line best = null;
        int bestD = Integer.MAX_VALUE;
        for (Line x : all) {
            if (x == l) continue;
            int d = below ? x.y0() - l.y1() : l.y0() - x.y1();
            if (d < 0) continue;
            if (d < bestD || (d == bestD && best != null
                    && (below ? x.y0() < best.y0() : x.y1() > best.y1()))) {
                best = x;
                bestD = d;
            }
        }
        return best;
    }

    /** 这一行实际落在哪个栏（新编号）；找不到就沿用旧编号。 */
    private static int ownerCol(List<Column> cols, Line l, int fallback) {
        for (Column c : cols) {
            if (has(c.lines(), l)) return c.index();
        }
        return fallback;
    }

    private static boolean has(List<Line> set, Line l) {
        for (Line x : set) {
            if (x == l) return true;
        }
        return false;
    }

    private static List<Box> boxesOf(List<Line> ls) {
        List<Box> out = new ArrayList<>(ls.size());
        for (Line l : ls) out.add(new Box(l.x0(), l.y0(), l.x1(), l.y1()));
        return out;
    }

    private static Box union(List<Line> ls) {
        int x0 = Integer.MAX_VALUE;
        int y0 = Integer.MAX_VALUE;
        int x1 = -1;
        int y1 = -1;
        for (Line l : ls) {
            x0 = Math.min(x0, l.x0());
            y0 = Math.min(y0, l.y0());
            x1 = Math.max(x1, l.x1());
            y1 = Math.max(y1, l.y1());
        }
        if (x1 < 0) return new Box(0, 0, 1, 1);
        return new Box(x0, y0, x1, y1);
    }

    private static Box boxOf(List<Column> cols, int index) {
        for (Column c : cols) {
            if (c.index() == index) return c.box();
        }
        return null;
    }

    /**
     * 图块合并：示意图被切成好几片（图例、箭头、色块各自成块）时，OCR 只能看到一堆碎片，
     * 拼版也不知道"这一大块是一张图"。空隙小于 1.5 个 TILE、另一轴有足够重叠、
     * 且缝里没有文字行夹着的，就并成一个插图区。
     */
    private static List<Box> mergeBlocks(List<Box> blocks, List<Line> lines, int k) {
        if (blocks.size() < 2) return blocks;
        int gapLimit = Math.max(8, (int) Math.round(TILE * MERGE_GAP_TILES) * k);
        List<Box> cur = new ArrayList<>(blocks);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < cur.size() && !changed; i++) {
                for (int j = i + 1; j < cur.size(); j++) {
                    Box a = cur.get(i);
                    Box b = cur.get(j);
                    if (!touch(a, b, gapLimit)) continue;
                    if (crossesText(a, b, lines)) continue;
                    cur.set(i, new Box(Math.min(a.x0(), b.x0()), Math.min(a.y0(), b.y0()),
                            Math.max(a.x1(), b.x1()), Math.max(a.y1(), b.y1())));
                    cur.remove(j);
                    changed = true;
                    break;
                }
            }
        }
        return cur;
    }

    private static boolean touch(Box a, Box b, int gapLimit) {
        int ox = Math.min(a.x1(), b.x1()) - Math.max(a.x0(), b.x0());
        int oy = Math.min(a.y1(), b.y1()) - Math.max(a.y0(), b.y0());
        int gapX = Math.max(0, Math.max(a.x0(), b.x0()) - Math.min(a.x1(), b.x1()));
        int gapY = Math.max(0, Math.max(a.y0(), b.y0()) - Math.min(a.y1(), b.y1()));
        if (gapX > gapLimit || gapY > gapLimit) return false;
        int minW = Math.min(a.x1() - a.x0(), b.x1() - b.x0());
        int minH = Math.min(a.y1() - a.y0(), b.y1() - b.y0());
        if (oy > 0 && ox > 0) return true; // 已经贴在一起
        if (oy > 0) return oy >= minH * MERGE_OVERLAP; // 左右并排
        if (ox > 0) return ox >= minW * MERGE_OVERLAP; // 上下排列
        return true; // 斜角相邻
    }

    /** 两个图块的缝里有没有文字行（有字就不能并，否则会把正文吞进图块）。 */
    private static boolean crossesText(Box a, Box b, List<Line> lines) {
        int gx0 = Math.max(a.x0(), b.x0());
        int gx1 = Math.min(a.x1(), b.x1());
        int gy0 = Math.max(a.y0(), b.y0());
        int gy1 = Math.min(a.y1(), b.y1());
        int x0;
        int x1;
        int y0;
        int y1;
        if (gx1 > gx0) { // 上下缝
            x0 = gx0;
            x1 = gx1;
            y0 = Math.min(a.y1(), b.y1());
            y1 = Math.max(a.y0(), b.y0());
        } else { // 左右缝
            x0 = Math.min(a.x1(), b.x1());
            x1 = Math.max(a.x0(), b.x0());
            y0 = gy0;
            y1 = gy1;
        }
        for (Line l : lines) {
            if (!"text".equals(l.kind()) && !"header".equals(l.kind())
                    && !"footer".equals(l.kind())) continue;
            if (l.x1() > x0 && l.x0() < x1 && l.y1() > y0 && l.y0() < y1) return true;
        }
        return false;
    }

    /**
     * 块类判定：整块墨迹占比很高（照片、灰度插图、色块）且够高，就不是文字行。
     * 文字行即使密排，笔画也只占外框的 20%~45%。
     */
    private static String kindOf(byte[] ink, int width, int x0, int y0, int x1, int y1) {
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
        return density >= IMAGE_DENSITY ? "image" : "text";
    }

    private static int countTrue(boolean[] a) {
        int n = 0;
        for (boolean b : a) {
            if (b) n++;
        }
        return n;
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
