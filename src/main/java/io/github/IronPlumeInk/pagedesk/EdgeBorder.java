package io.github.IronPlumeInk.pagedesk;

/**
 * 扫描仪黑边：贴页边一条几乎纯黑（或中灰）的细带，来自盖板边缘、文档边界、
 * 或者 ADF 走纸时露出来的背景。它是"这是扫描件"最直白的证据之一——
 * 原生 PDF 不会有。
 *
 * <p>为什么不能靠归一化顺手带走：这条带又暗又平，正好落进
 * {@link PaperWhitener} 的"深色插图"判据里被整块保护下来，一个像素都不动。
 *
 * <p>判据同样是形状，不是亮度：
 * <ol>
 *   <li>从页边往里数，连续若干条**平行于该边的整条线**上，暗像素占比 ≥ {@link #DARK_FRAC}——
 *       正文的任意一行都到不了（一行的墨覆盖率最多三成），满版图能到；</li>
 *   <li>厚度不超过短边的 {@link #MAX_FRAC}（A4@300dpi 约 2% ≈ 5mm）；</li>
 *   <li>紧贴黑边内侧 {@link #INNER} 像素必须是**亮纸**——这条把满版出血图挡在外面：
 *       照片的边也是黑的，但照片里面还是暗的，纸的里面是白的。</li>
 * </ol>
 */
final class EdgeBorder {

    private EdgeBorder() {
    }

    /** 一条边线上暗像素占比达到这个值才算黑边。正文行永远到不了。 */
    static final double DARK_FRAC = 0.80;
    /** 暗：亮度低于全页纸色的这个比例。盖板灰边（约 0.5 倍纸色）也算。 */
    static final double DARK_LEVEL = 0.72;
    /** 黑边最宽：短边的这个比例。再宽就不是盖板边，是页面内容。 */
    static final double MAX_FRAC = 0.02;
    /** 黑边内侧这么多像素必须是亮纸，用来区分"黑边 + 白纸"和"出血图"。 */
    private static final int INNER = 24;
    /** 内侧要比黑边亮这么多才算"跳回纸色"。出血图的边上没有这个跳变。 */
    private static final int MIN_JUMP = 60;
    /** 内侧还要够平：纸是平的，画面不是。 */
    private static final int MAX_INNER_RANGE = 40;

    /** 四条边各自的黑边厚度（像素），下标 0 左 1 右 2 上 3 下；0 表示这条边没有。 */
    static int[] detect(GrayImage img) {
        int[] out = new int[4];
        int paper = PaperWhitener.paperLevel(img);
        if (paper < 110) return out;
        int limit = (int) Math.max(2, Math.min(img.width, img.height) * MAX_FRAC);
        int level = (int) (paper * DARK_LEVEL);
        for (int side = 0; side < 4; side++) {
            out[side] = measure(img, paper, level, side, limit);
        }
        return out;
    }

    private static int measure(GrayImage img, int paper, int level, int side, int limit) {
        int w = img.width;
        int h = img.height;
        int thickness = 0;
        for (int k = 0; k < limit; k++) {
            int dark = 0;
            int n = 0;
            if (side < 2) {
                int x = side == 0 ? k : w - 1 - k;
                for (int y = 0; y < h; y++) {
                    n++;
                    if ((img.data[y * w + x] & 0xFF) < level) dark++;
                }
            } else {
                int y = side == 2 ? k : h - 1 - k;
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    n++;
                    if ((img.data[row + x] & 0xFF) < level) dark++;
                }
            }
            if (n == 0 || dark < n * DARK_FRAC) break;
            thickness = k + 1;
        }
        if (thickness == 0) return 0;

        // 只取这条边的中段来判"内侧是不是纸"：整条边从左到右有照明梯度，
        // 用全宽求起伏会把梯度本身当成"画面有起伏"，上边缘因此永远判不出来。
        int span = side < 2 ? h : w;
        int span0 = span / 4;
        int span1 = span - span0;

        // 内侧必须**跳**回纸色：出血图的黑边里面还是暗的（或是有起伏的画面），
        // 纸的黑边里面是又亮又平的一片。用"跳变 + 平坦"而不是"比全页纸色亮"，
        // 因为照明梯度下页边那一圈本来就比全页纸色暗（实测左缘 174 vs 全页 232）。
        long borderSum = 0;
        long borderCount = 0;
        for (int k = 0; k < thickness; k++) {
            borderSum += stripSum(img, side, k, span0, span1);
            borderCount += stripCount(side, img, k, span0, span1);
        }
        long innerSum = 0;
        long innerCount = 0;
        int[] hist = new int[256];
        for (int k = thickness; k < thickness + INNER; k++) {
            if (k >= (side < 2 ? w : h)) break;
            innerSum += stripSum(img, side, k, span0, span1);
            innerCount += stripCount(side, img, k, span0, span1);
            stripHist(img, side, k, span0, span1, hist);
        }
        if (borderCount == 0 || innerCount == 0) return 0;
        int borderMean = (int) (borderSum / borderCount);
        int innerMean = (int) (innerSum / innerCount);
        int range = percentile(hist, innerCount, 0.95) - percentile(hist, innerCount, 0.05);
        return (innerMean >= borderMean + MIN_JUMP && range <= MAX_INNER_RANGE) ? thickness : 0;
    }

    private static long stripSum(GrayImage img, int side, int k, int from, int to) {
        int w = img.width;
        int h = img.height;
        long sum = 0;
        if (side < 2) {
            int x = side == 0 ? k : w - 1 - k;
            if (x < 0 || x >= w) return 0;
            for (int y = from; y < to; y++) sum += img.data[y * w + x] & 0xFF;
        } else {
            int y = side == 2 ? k : h - 1 - k;
            if (y < 0 || y >= h) return 0;
            int row = y * w;
            for (int x = from; x < to; x++) sum += img.data[row + x] & 0xFF;
        }
        return sum;
    }

    private static long stripCount(int side, GrayImage img, int k, int from, int to) {
        int w = img.width;
        int h = img.height;
        if (side < 2) {
            int x = side == 0 ? k : w - 1 - k;
            return x < 0 || x >= w ? 0 : Math.max(0, to - from);
        }
        int y = side == 2 ? k : h - 1 - k;
        return y < 0 || y >= h ? 0 : Math.max(0, to - from);
    }

    private static void stripHist(GrayImage img, int side, int k, int from, int to, int[] hist) {
        int w = img.width;
        int h = img.height;
        if (side < 2) {
            int x = side == 0 ? k : w - 1 - k;
            if (x < 0 || x >= w) return;
            for (int y = from; y < to; y++) hist[img.data[y * w + x] & 0xFF]++;
        } else {
            int y = side == 2 ? k : h - 1 - k;
            if (y < 0 || y >= h) return;
            int row = y * w;
            for (int x = from; x < to; x++) hist[img.data[row + x] & 0xFF]++;
        }
    }

    private static int percentile(int[] hist, long total, double q) {
        long target = (long) (total * q);
        long acc = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= target) return v;
        }
        return 255;
    }

    /** 把测出来的黑边填成纯白。 {@code THICKNESS} 里没有的边不动。 */
    static void clear(GrayImage img, int[] thickness) {
        int w = img.width;
        int h = img.height;
        for (int side = 0; side < 4; side++) {
            int t = thickness[side];
            if (t <= 0) continue;
            if (side < 2) {
                int x0 = side == 0 ? 0 : w - t;
                for (int y = 0; y < h; y++) {
                    int row = y * w;
                    for (int x = x0; x < x0 + t; x++) img.data[row + x] = (byte) 255;
                }
            } else {
                int y0 = side == 2 ? 0 : h - t;
                for (int y = y0; y < y0 + t; y++) {
                    int row = y * w;
                    for (int x = 0; x < w; x++) img.data[row + x] = (byte) 255;
                }
            }
        }
    }

    /** 黑边总面积占比，给控制台备注用。 */
    static double ratio(GrayImage img, int[] thickness) {
        int w = img.width;
        int h = img.height;
        long sum = 0;
        for (int i = 0; i < 4; i++) {
            if (thickness[i] <= 0) continue;
            sum += (long) thickness[i] * (i < 2 ? h : w);
        }
        return (double) sum / ((double) w * h);
    }
}