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
 * 3. 掩膜做一格盒式模糊得到 0~1 的软边 alpha（硬边界会在图上留下方框印子），
 *    压平的同一次遍历里按 alpha 把照片区混回原值——不需要额外存一份整页副本。
 *
 * 混合必须在压平那一遍里做完：alpha 只存在粗网格上（几十 KB），
 * 若先把原图整页复制一份再回贴，600dpi A4 每页要多占约 70MB。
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
    /** 软边模糊半径（格）。只做 1 格：软边只往图块内部收，不向外扩。 */
    private static final int FEATHER = 1;
    /** 局部纸色参考的最大值半径（格）。4 格 ≈ 128px，够跨过照明梯度又不至于把图块吞掉。 */
    private static final int REF_RADIUS = 4;
    /** 连通块占自己外接矩形的比例下限。低于它说明图块是散落在全页的，补成矩形会吞掉正文。 */
    private static final double BOX_FILL = 0.25;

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
     * 图块掩膜：粗网格上的"这块是不是图"和 0~1 的软边权重。
     * 图文混排净化（{@link #clean}）与印刷还原（{@link PrintCleaner}）共用同一份掩膜。
     */
    static final class Mask {
        final int cols;
        final int rows;
        final boolean[] photo;
        final float[] alpha;
        final int photoTiles;
        final int covered;

        Mask(int cols, int rows, boolean[] photo, float[] alpha, int photoTiles, int covered) {
            this.cols = cols;
            this.rows = rows;
            this.photo = photo;
            this.alpha = alpha;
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
                    || tileMean[i] < ref[i] - DARK_TILE;
            photo[i] = isPhoto;
            if (isPhoto) photoTiles++;
        }

        fillBoxes(photo, cols, rows);
        int covered = 0;
        for (boolean p : photo) if (p) covered++;
        // 覆盖过半说明整页就是一张图（漫画/封面/整版插图），别动
        if (covered > tiles * maxPhotoRatio) return null;

        // 软边只往图块内部收：往外扩会在每张图周围留一圈没刷白的灰环，
        // 而误检出来的零星图块会让整页纸面变得斑驳。代价是图块最外一格（32px）
        // 会被压掉一部分，照片边缘轻微提亮——这块本来也不送 OCR。
        float[] alpha = feather(photo, cols, rows, FEATHER);
        for (int i = 0; i < alpha.length; i++) if (!photo[i]) alpha[i] = 0f;
        return new Mask(cols, rows, photo, alpha, photoTiles, covered);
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
            System.out.printf("[clean] 纸色=%d 图块=%d/%d 保护=%d/%d 网格=%dx%d%n",
                    paper, m.photoTiles, m.cols * m.rows, m.covered, m.cols * m.rows, m.cols, m.rows);
        }
        return BackgroundFlattener.flatten(img, true,
                new AlphaBlend(new AlphaMap(m, img.width, img.height)));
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
     */
    private static void fillBoxes(boolean[] mask, int cols, int rows) {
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
        }
    }

    /** 掩膜转 0~1 的软边：先两遍盒式模糊（横、纵），边界按复制处理。 */
    private static float[] feather(boolean[] mask, int cols, int rows, int r) {
        float[] a = new float[mask.length];
        for (int i = 0; i < mask.length; i++) a[i] = mask[i] ? 1f : 0f;
        float[] tmp = new float[mask.length];
        float denom = 2 * r + 1;
        for (int y = 0; y < rows; y++) {
            int row = y * cols;
            float sum = 0;
            for (int x = -r; x <= r; x++) sum += a[row + clampIdx(x, cols)];
            for (int x = 0; x < cols; x++) {
                tmp[row + x] = sum / denom;
                sum -= a[row + clampIdx(x - r, cols)];
                sum += a[row + clampIdx(x + r + 1, cols)];
            }
        }
        for (int x = 0; x < cols; x++) {
            float sum = 0;
            for (int y = -r; y <= r; y++) sum += tmp[clampIdx(y, rows) * cols + x];
            for (int y = 0; y < rows; y++) {
                a[y * cols + x] = sum / denom;
                sum -= tmp[clampIdx(y - r, rows) * cols + x];
                sum += tmp[clampIdx(y + r + 1, rows) * cols + x];
            }
        }
        return a;
    }

    private static int clampIdx(int v, int n) {
        return v < 0 ? 0 : Math.min(v, n - 1);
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
     * 把粗网格上的 alpha 双线性插值成整页软边，逐行缓存，避免每个像素重复算 4 次网格查表。
     * 返回 0 表示"整页随便压"，1 表示"原样保留"。
     */
    static final class AlphaMap {
        private final float[] alpha;
        private final int cols;
        private final int rows;
        private final int w;
        private final int h;
        private final float[] row;
        private int rowY = -1;

        AlphaMap(Mask m, int w, int h) {
            this.alpha = m.alpha;
            this.cols = m.cols;
            this.rows = m.rows;
            this.w = w;
            this.h = h;
            this.row = new float[w];
        }

        float at(int x, int y) {
            if (y != rowY) {
                fillRow(y);
                rowY = y;
            }
            return row[x];
        }

        private void fillRow(int y) {
            double gy = rows > 1 ? (double) y / (h - 1) * (rows - 1) : 0;
            int r0 = (int) gy;
            int r1 = Math.min(r0 + 1, rows - 1);
            double wy = gy - r0;
            for (int x = 0; x < w; x++) {
                double gx = cols > 1 ? (double) x / (w - 1) * (cols - 1) : 0;
                int c0 = (int) gx;
                int c1 = Math.min(c0 + 1, cols - 1);
                double wx = gx - c0;
                double a = alpha[r0 * cols + c0] * (1 - wx) + alpha[r0 * cols + c1] * wx;
                double b = alpha[r1 * cols + c0] * (1 - wx) + alpha[r1 * cols + c1] * wx;
                row[x] = (float) (a * (1 - wy) + b * wy);
            }
        }
    }

    /** 压平时按软边把图块像素原样盖回去。 */
    private static final class AlphaBlend implements BackgroundFlattener.Blend {
        private final AlphaMap map;

        AlphaBlend(AlphaMap map) {
            this.map = map;
        }

        @Override
        public int blend(int x, int y, int original, int flattened) {
            double k = map.at(x, y);
            if (k <= 0) return flattened;
            if (k >= 1) return original;
            return (int) Math.round(original * k + flattened * (1 - k));
        }
    }
}