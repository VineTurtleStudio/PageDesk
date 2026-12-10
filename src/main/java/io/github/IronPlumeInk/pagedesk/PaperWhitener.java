package io.github.IronPlumeInk.pagedesk;

/**
 * 图文混排页的白底净化：整页压平纸底，但把"照片/插图"区块原样保留。
 *
 * 为什么需要单独一套：{@link BackgroundFlattener} 只要照片占比超过 3% 就整页放弃压平，
 * 于是图鉴、教材、画册里那些"一段文字 + 一张图"的页永远是灰底，看着脏。
 *
 * 做法：
 * 1. 32px 图块统计（均值 / 95 分位 / 极差），按"比纸色暗一截 + 块内有起伏"标出照片块；
 *    整块都比纸暗很多（纯深色色块/黑底插画）也算照片块。
 * 2. 成片的照片块补成外接矩形（照片里的高光/渐变区会漏标），并核一遍总覆盖率——
 *    覆盖过半说明这页主体就是图，交给调用方按"整页插图"处理。
 * 3. 矩形再按像素向内收：图块是 32px 的格子，外接矩形比真实照片边界最多胖出 31px，
 *    这一圈是纸，必须让出去（否则纸上会留一道灰框，在纯白页上肉眼可见）。
 *    逐边看"这一条是不是纸"（归一化亮度 ≥232 的像素占 60% 以上）往内收，
 *    收到照片内容那一列/行就停。
 * 4. 保护按像素矩形算，边缘 2px 线性过渡（{@link RectAlpha}）：alpha=1 处一个像素不动。
 *
 * 掩膜本身（{@link #analyze}）与具体清理算法解耦：图文混排净化（{@link #clean}）和
 * 印刷品还原（{@link PrintCleaner}）共用同一份"哪里是图"的判断。
 */
public final class PaperWhitener {

    private PaperWhitener() {
    }

    /** 图块边长。和 PageStats/LayoutAnalyzer 同一尺度，便于日后共用掩膜。 */
    public static final int TILE = 32;
    /** 图块 95 分位比纸色低这么多 -> 大概率是图（正文页的墨字只占块内一小部分，p95 仍是纸）。 */
    private static final int PHOTO_DROP = 24;
    /** 图块内极差够大 -> 有内容起伏，不是一块死黑边。 */
    private static final int PHOTO_RANGE = 20;
    /** 整块均值比纸色低这么多 -> 深色图块，即便没起伏也当图。 */
    private static final int DARK_TILE = 45;
    /**
     * 判"深色图块"时还要求块内起伏不超过这个值。
     *
     * 少了这条，密排正文块（一格里 20%~30% 是墨，均值比纸暗 45 以上、起伏却有 180）
     * 会被当成深色插图保护起来：整段正文既不归一化也不净化，在纯白页上留一片灰。
     * 深色插图/黑底是"又暗又平"，正文是"又暗又花"，用起伏把两者分开。
     */
    private static final int UNIFORM_RANGE = 60;
    /** 局部纸色参考的最大值半径（格）。4 格 ≈ 128px，够跨过照明梯度又不至于把图块吞掉。 */
    private static final int REF_RADIUS = 4;
    /** 连通块占自己外接矩形的比例下限。低于它说明图块是散落在全页的，补成矩形会吞掉正文。 */
    private static final double BOX_FILL = 0.25;
    /** 收边判据：归一化亮度 ≥ 此值算"纸"（与 PrintCleaner.WHITE 同量级，略严一点防误收）。 */
    private static final int EDGE_PAPER_N = 232;
    /** 一条边上"纸"的占比达到多少才认为整条都是纸，可以往里收。 */
    private static final double EDGE_PAPER_FRAC = 0.6;
    /** 每条边最多往里收多少像素（超过 48px 说明不是格子误差，是照片边缘本来就亮，别收了）。 */
    private static final int EDGE_SHRINK_MAX = 48;
    /** 收边后矩形任一边不得小于此值，防止把小块收没。 */
    private static final int EDGE_MIN_SIDE = 24;
    /** alpha 过渡宽度（像素）。纸在这圈里是纯白/接近白，几乎看不出来。 */
    private static final int ALPHA_RAMP = 2;

    /** 可分离最大值滤波（网格上），用于求"这一带最亮的纸"。 */
    private static int[] maxGrid(int[] v, int cols, int rows, int r) {
        int[] tmp = new int[v.length];
        int[] out = new int[v.length];
        for (int y = 0; y < rows; y++) {
            int row = y * cols;
            for (int x = 0; x < cols; x++) {
                int best = 0;
                for (int xx = Math.max(0, x - r); xx <= Math.min(cols - 1, x + r); xx++) {
                    if (v[row + xx] > best) best = v[row + xx];
                }
                tmp[row + x] = best;
            }
        }
        for (int x = 0; x < cols; x++) {
            for (int y = 0; y < rows; y++) {
                int best = 0;
                for (int yy = Math.max(0, y - r); yy <= Math.min(rows - 1, y + r); yy++) {
                    if (tmp[yy * cols + x] > best) best = tmp[yy * cols + x];
                }
                out[y * cols + x] = best;
            }
        }
        return out;
    }

    /**
     * 图块掩膜：哪一块是图（图块级，用于页型判断与去灰尘保护），
     * 以及用于像素保护的矩形（像素级）。
     */
    static final class Mask {
        final int cols;
        final int rows;
        final boolean[] photo;
        /** 像素坐标的矩形，每 4 个一组 x0,y0,x1,y1（半开区间）。 */
        final int[] rects;
        final int rectCount;
        final int photoTiles;
        final int covered;

        Mask(int cols, int rows, boolean[] photo, int[] rects, int rectCount,
             int photoTiles, int covered) {
            this.cols = cols;
            this.rows = rows;
            this.photo = photo;
            this.rects = rects;
            this.rectCount = rectCount;
            this.photoTiles = photoTiles;
            this.covered = covered;
        }
    }

    /**
     * 只算掩膜，不动像素。
     *
     * @param maxPhotoRatio 图块覆盖率上限（0~1）；超过返回 null，表示整页以图为主。
     */
    static Mask analyze(GrayImage img, double maxPhotoRatio) {
        int w = img.width;
        int h = img.height;
        if (w < TILE * 4 || h < TILE * 4) return null;
        int cols = (w + TILE - 1) / TILE;
        int rows = (h + TILE - 1) / TILE;
        int tiles = cols * rows;
        boolean[] photo = new boolean[tiles];
        int photoTiles = 0;
        int[] tileMean = new int[tiles];
        int[] tileP95 = new int[tiles];
        int[] tileRange = new int[tiles];
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                int x0 = tx * TILE;
                int y0 = ty * TILE;
                int x1 = Math.min(w, x0 + TILE);
                int y1 = Math.min(h, y0 + TILE);
                int[] hist = new int[256];
                long sum = 0;
                int n = 0;
                int min = 255;
                int max = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * w;
                    for (int x = x0; x < x1; x++) {
                        int v = img.data[row + x] & 0xFF;
                        hist[v]++;
                        sum += v;
                        n++;
                        if (v < min) min = v;
                        if (v > max) max = v;
                    }
                }
                if (n == 0) continue;
                tileMean[ty * cols + tx] = (int) (sum / n);
                tileP95[ty * cols + tx] = percentile(hist, n, 0.95);
                tileRange[ty * cols + tx] = max - min;
            }
        }
        // 纸色要用"局部"参考：整页 p90 在左暗右亮的照明梯度下会把左半边纸当成图
        // （实测 25% 的图块被误标）。这里对图块的 p95 再取一次大半径最大值，
        // 得到"这一带最亮的纸"当地参考。
        int[] ref = maxGrid(tileP95, cols, rows, REF_RADIUS);
        for (int i = 0; i < tiles; i++) {
            boolean isPhoto = (tileP95[i] < ref[i] - PHOTO_DROP && tileRange[i] >= PHOTO_RANGE)
                    || (tileMean[i] < ref[i] - DARK_TILE && tileRange[i] <= UNIFORM_RANGE);
            photo[i] = isPhoto;
            if (isPhoto) photoTiles++;
        }

        int[] rects = fillBoxes(photo, cols, rows);
        int covered = 0;
        for (boolean p : photo) if (p) covered++;
        // 覆盖过半说明整页就是一张图（漫画/封面/整版插图），别动
        if (covered > tiles * maxPhotoRatio) return null;

        // 图块矩形往外多包了最多 31px 的纸，按像素收回到真实照片边界
        int dense = 0;
        for (int i = 0; i < rects.length; i += 4) {
            // 图块是 ceil 出来的，最后一个图块的矩形边界会超出图像 31px，先夹回页内
            int x0 = Math.max(0, rects[i]);
            int y0 = Math.max(0, rects[i + 1]);
            int x1 = Math.min(w, rects[i + 2]);
            int y1 = Math.min(h, rects[i + 3]);
            if (x0 < 0 || x1 - x0 < 8 || y1 - y0 < 8) continue;
            int[] r = shrinkToContent(img, ref, cols, x0, y0, x1, y1);
            rects[dense] = r[0];
            rects[dense + 1] = r[1];
            rects[dense + 2] = r[2];
            rects[dense + 3] = r[3];
            dense += 4;
        }
        return new Mask(cols, rows, photo, rects, dense / 4, photoTiles, covered);
    }

    /**
     * 把一条边往里收：只要这一条"基本是纸"就继续收，收到照片内容那一列/行为止。
     * 收 31px 是格子误差，收 48px 还不够就说明照片边缘本身就亮（白底图、留白多的插画），
     * 这时候不该再收——再收就啃进照片了。
     */
    private static int[] shrinkToContent(GrayImage img, int[] ref, int cols,
                                         int x0, int y0, int x1, int y1) {
        for (int step = 0; step < EDGE_SHRINK_MAX; step++) {
            if (x1 - x0 <= EDGE_MIN_SIDE) break;
            if (!isPaperLine(img, ref, cols, x0, y0, x0 + 1, y1, true)) break;
            x0++;
        }
        for (int step = 0; step < EDGE_SHRINK_MAX; step++) {
            if (x1 - x0 <= EDGE_MIN_SIDE) break;
            if (!isPaperLine(img, ref, cols, x1 - 1, y0, x1, y1, true)) break;
            x1--;
        }
        for (int step = 0; step < EDGE_SHRINK_MAX; step++) {
            if (y1 - y0 <= EDGE_MIN_SIDE) break;
            if (!isPaperLine(img, ref, cols, x0, y0, x1, y0 + 1, false)) break;
            y0++;
        }
        for (int step = 0; step < EDGE_SHRINK_MAX; step++) {
            if (y1 - y0 <= EDGE_MIN_SIDE) break;
            if (!isPaperLine(img, ref, cols, x0, y1 - 1, x1, y1, false)) break;
            y1--;
        }
        return new int[]{x0, y0, x1, y1};
    }

    /** 一条 1px 宽的列（或行）是否基本是纸：归一化亮度 ≥EDGE_PAPER_N 的像素占 60% 以上。 */
    private static boolean isPaperLine(GrayImage img, int[] ref, int cols,
                                       int x0, int y0, int x1, int y1, boolean vertical) {
        int len = vertical ? (y1 - y0) : (x1 - x0);
        if (len <= 0) return false;
        int step = Math.max(1, len / 96);
        int total = 0;
        int paper = 0;
        for (int i = 0; i < len; i += step) {
            int x = vertical ? x0 : x0 + i;
            int y = vertical ? y0 + i : y0;
            int v = img.data[y * img.width + x] & 0xFF;
            int p = ref[(y / TILE) * cols + x / TILE];
            if (p < 96) p = 96;
            int n = (int) Math.min(255L, 255L * v / p);
            if (n >= EDGE_PAPER_N) paper++;
            total++;
        }
        return total > 0 && paper >= total * EDGE_PAPER_FRAC;
    }

    /**
     * @param maxPhotoRatio 图块覆盖率上限（0~1）。超过即认为整页以图为主，不动它。
     * @return 是否真的压平了（整页都是图、或纸底本来就白，会返回 false）。
     */
    public static boolean clean(GrayImage img, double maxPhotoRatio) {
        if (img.width < TILE * 4 || img.height < TILE * 4) return false;

        int paper = paperLevel(img);
        if (paper < 110) return false;   // 整页偏暗，不是"纸 + 墨"结构
        if (paper >= 250) return false;  // 纸已经够白，没必要重采样

        Mask m = analyze(img, maxPhotoRatio);
        if (m == null) return false;
        // 一个图块都没标出来、纸又已经比较白：没什么可做的
        if (m.photoTiles == 0 && paper > 225) return false;
        if (Boolean.getBoolean("pagedesk.debug.clean")) {
            System.out.printf("[clean] 纸色=%d 图块=%d/%d 保护=%d/%d 矩形=%d 网格=%dx%d%n",
                    paper, m.photoTiles, m.cols * m.rows, m.covered, m.cols * m.rows,
                    m.rectCount, m.cols, m.rows);
        }
        return BackgroundFlattener.flatten(img, true, new AlphaBlend(m));
    }

    /** 纸色：全页亮度的 90 分位（降采样后统计，省时间）。 */
    static int paperLevel(GrayImage img) {
        GrayImage s = img.width > 900 ? img.downscale(4) : img;
        int[] hist = new int[256];
        for (byte b : s.data) hist[b & 0xFF]++;
        return percentile(hist, s.data.length, 0.90);
    }

    /**
     * 按连通块补成矩形：照片/插图几乎都是矩形的，块内的亮部（渐变高光）容易被漏标，
     * 漏一两个图块就会在图上刷出一道白条。取连通块的外接矩形最稳。
     * 但散落在全页的零星图块（含噪点、误标的文字块）外接矩形会覆盖大半个页面，
     * 所以只有"连通块基本填满外接矩形"时才补。
     *
     * @return 每 4 个一组 x0,y0,x1,y1，图块坐标（乘 TILE 得像素）；已合并的位用 x0=-1 占位
     */
    private static int[] fillBoxes(boolean[] mask, int cols, int rows) {
        int[] rects = new int[8];
        int count = 0;
        boolean[] seen = new boolean[mask.length];
        int[] stack = new int[mask.length];
        for (int start = 0; start < mask.length; start++) {
            if (!mask[start] || seen[start]) continue;
            int top = 0;
            stack[top++] = start;
            seen[start] = true;
            int x0 = Integer.MAX_VALUE;
            int y0 = Integer.MAX_VALUE;
            int x1 = -1;
            int y1 = -1;
            int size = 0;
            while (top > 0) {
                int p = stack[--top];
                int x = p % cols;
                int y = p / cols;
                size++;
                if (x < x0) x0 = x;
                if (y < y0) y0 = y;
                if (x > x1) x1 = x;
                if (y > y1) y1 = y;
                if (x > 0 && mask[p - 1] && !seen[p - 1]) {
                    seen[p - 1] = true;
                    stack[top++] = p - 1;
                }
                if (x < cols - 1 && mask[p + 1] && !seen[p + 1]) {
                    seen[p + 1] = true;
                    stack[top++] = p + 1;
                }
                if (y > 0 && mask[p - cols] && !seen[p - cols]) {
                    seen[p - cols] = true;
                    stack[top++] = p - cols;
                }
                if (y < rows - 1 && mask[p + cols] && !seen[p + cols]) {
                    seen[p + cols] = true;
                    stack[top++] = p + cols;
                }
            }
            if (size < 3) continue;
            int bw = x1 - x0 + 1;
            int bh = y1 - y0 + 1;
            if (size < bw * bh * BOX_FILL) continue;
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) mask[y * cols + x] = true;
            }
            if (count == rects.length) rects = java.util.Arrays.copyOf(rects, count * 2);
            rects[count++] = x0 * TILE;
            rects[count++] = y0 * TILE;
            rects[count++] = x1 * TILE + TILE;
            rects[count++] = y1 * TILE + TILE;
        }
        return count == rects.length ? rects : java.util.Arrays.copyOf(rects, count);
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

    /**
     * 像素级保护：矩形内 alpha=1，边缘 2px 线性过渡，矩形外 0。
     * 图块级 alpha 让照片边界只能精确到 32px，压在纯白纸上就是一圈灰框；
     * 这里按像素算，纸一直白到照片边缘。
     */
    static final class RectAlpha {
        private final int[] rects;
        private final int count;

        RectAlpha(Mask m) {
            this.rects = m.rects;
            this.count = m.rectCount;
        }

        float at(int x, int y) {
            if (count == 0) return 0f;
            float best = 0f;
            for (int i = 0; i < count * 4; i += 4) {
                int dx = Math.min(x - rects[i], rects[i + 2] - 1 - x);
                int dy = Math.min(y - rects[i + 1], rects[i + 3] - 1 - y);
                if (dx < 0 || dy < 0) continue;
                int d = Math.min(dx, dy);
                float a = d >= ALPHA_RAMP ? 1f : (d + 1f) / ALPHA_RAMP;
                if (a > best) {
                    best = a;
                    if (best >= 1f) break;
                }
            }
            return best;
        }
    }

    /** 压平时按软边把图块像素原样盖回去。 */
    private static final class AlphaBlend implements BackgroundFlattener.Blend {
        private final RectAlpha map;

        AlphaBlend(Mask m) {
            this.map = new RectAlpha(m);
        }

        @Override
        public int blend(int x, int y, int original, int flattened) {
            float k = map.at(x, y);
            if (k <= 0f) return flattened;
            if (k >= 1f) return original;
            return (int) Math.round(original * k + flattened * (1 - k));
        }
    }
}