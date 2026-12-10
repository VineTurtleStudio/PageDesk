package io.github.IronPlumeInk.pagedesk;

/**
 * 装订阴影/拍摄暗带处理：把"整条被压暗的纸"判成纸、刷成纯白，而不是当成深色插图保护起来。
 *
 * 问题的形状（实测）：比局部纸底搜索半径（约 1cm）更宽的一条暗带，里面找不到亮纸，
 * 归一化后的局部纸底就等于暗带自己；再加上 {@link PaperWhitener} 会把"又暗又平"的
 * 图块判成深色插图保护下来，于是那条既不变白也不变黑，原样留在成品上。
 *
 * 判据不是亮度，是**形状**：照片/插图是两维都有限的矩形，而书脊阴影是长条形、
 * 且一定贴着页边——要么占满页高、只占一小条页宽并靠左/右，要么反过来。
 *
 * 处理分两步，顺序很重要：
 * <ol>
 *   <li>{@link #detect} 找暗带（32px 格取 95 分位当当地纸色，暗格连片，外接框必须长条贴边）；</li>
 *   <li>先把整页按原来的归一化曲线处理完——局部纸底用**没抬过**的图像算，
 *       否则抬亮的白纸会把旁边正常纸的纸底带高，边缘留一圈灰；</li>
 *   <li>{@link #whiten} 再把暗带里的"纸"直接判成 255：判据是
 *       像素 ≥ {@link #PAPER_FRAC} × 当地纸色。墨（笔画、字腔）远在这条线以下，保持不动，
 *       于是纸纯白、字仍黑，和页面其余部分看不出接缝。</li>
 * </ol>
 * 暗到 {@link #MIN_PEAK} 以下的区域不动：那种暗带里没有可恢复的信息。
 */
final class ShadowLifter {

    private ShadowLifter() {
    }

    /** 统计格边长。与掩膜同尺度，一格大致一个字高。 */
    static final int CELL = 32;
    /** 当地纸色低于此值不算暗带：已经接近纯黑，刷白只会炸出噪点。 */
    static final int MIN_PEAK = 45;
    /** 暗格判据：当地纸色低于全页纸色的这个比例（比正常纸暗两成以上）。 */
    static final double DARK_RATIO = 0.78;
    /** 暗带最小面积（像素）。太小的是墨块、标点、装订孔。 */
    static final int MIN_AREA = 60000;
    /** 暗带最大面积占比。再大就不是"一条阴影"，而是整页深色版面。 */
    static final double MAX_AREA_FRAC = 0.45;
    /** 长条判据：长度至少占页面这个比例。 */
    static final double BAND_LONG = 0.5;
    /** 长条判据：宽度至多占页面这个比例（再宽就是插图或整版暗底）。 */
    static final double BAND_SHORT = 0.30;
    /** 长条判据：必须贴着页边（离边不超过页面这个比例）。 */
    static final double BAND_MARGIN = 0.10;
    /**
     * 判纸线：像素 ≥ 当地纸色的这个比例就当纸。
     * 归一化的白点是 210/255 ≈ 0.82，取 0.80 与它对齐——纸面上的噪声和渐变都在线上。
     */
    static final double PAPER_FRAC = 0.80;
    /** 暗带往外多处理这么多像素，把检测边界上的过渡带一起吃掉。 */
    private static final int MARGIN = 8;
    /**
     * 保护矩形内部 p95−p5 超过这个值就认为它是真内容而不是阴影雾。
     * 与 {@link PaperWhitener} 的"又暗又平才是插图"用的是同一把尺子。
     */
    static final int CONTENT_RANGE = 80;
    /** 保护矩形有多大比例落在暗带里就算"雾"。带边的矩形常常只探出几个像素。 */
    private static final double INSIDE_FRAC = 0.85;

    /** 一条暗带的外接框（像素，半开区间）。 */
    record Band(int x0, int y0, int x1, int y1) {
    }

    /** 找暗带。返回空数组表示这页没有需要处理的阴影。 */
    static Band[] detect(GrayImage img) {
        int w = img.width;
        int h = img.height;
        if (w < CELL * 8 || h < CELL * 8) return new Band[0];
        int paper = PaperWhitener.paperLevel(img);
        if (paper < 120) return new Band[0];

        int cols = (w + CELL - 1) / CELL;
        int rows = (h + CELL - 1) / CELL;
        int[] p95 = cellP95(img, cols, rows);
        int threshold = (int) (paper * DARK_RATIO);
        boolean[] dark = new boolean[cols * rows];
        int darkCells = 0;
        for (int i = 0; i < dark.length; i++) {
            if (p95[i] < MIN_PEAK || p95[i] >= threshold) continue;
            dark[i] = true;
            darkCells++;
        }
        if (darkCells == 0) return new Band[0];

        boolean[] seen = new boolean[dark.length];
        int[] stack = new int[dark.length];
        double maxArea = w * (double) h * MAX_AREA_FRAC;
        Band[] found = new Band[8];
        int n = 0;
        for (int start = 0; start < dark.length; start++) {
            if (!dark[start] || seen[start]) continue;
            int top = 0;
            int cx0 = Integer.MAX_VALUE;
            int cy0 = Integer.MAX_VALUE;
            int cx1 = -1;
            int cy1 = -1;
            stack[top++] = start;
            seen[start] = true;
            while (top > 0) {
                int p = stack[--top];
                int x = p % cols;
                int y = p / cols;
                if (x < cx0) cx0 = x;
                if (y < cy0) cy0 = y;
                if (x > cx1) cx1 = x;
                if (y > cy1) cy1 = y;
                if (x > 0 && dark[p - 1] && !seen[p - 1]) { seen[p - 1] = true; stack[top++] = p - 1; }
                if (x < cols - 1 && dark[p + 1] && !seen[p + 1]) { seen[p + 1] = true; stack[top++] = p + 1; }
                if (y > 0 && dark[p - cols] && !seen[p - cols]) { seen[p - cols] = true; stack[top++] = p - cols; }
                if (y < rows - 1 && dark[p + cols] && !seen[p + cols]) { seen[p + cols] = true; stack[top++] = p + cols; }
            }
            int x0 = cx0 * CELL;
            int y0 = cy0 * CELL;
            int x1 = Math.min(w, (cx1 + 1) * CELL);
            int y1 = Math.min(h, (cy1 + 1) * CELL);
            double area = (double) (x1 - x0) * (y1 - y0);
            boolean band = area >= MIN_AREA && area <= maxArea && isBand(x0, y0, x1, y1, w, h);
            if (Boolean.getBoolean("pagedesk.debug.clean")) {
                System.out.printf("[shadow] 暗块 %dx%d at (%d,%d) 长条=%s -> %s%n",
                        x1 - x0, y1 - y0, x0, y0, isBand(x0, y0, x1, y1, w, h), band ? "刷白" : "放过");
            }
            if (!band) continue;
            if (n == found.length) found = java.util.Arrays.copyOf(found, n * 2);
            found[n++] = new Band(Math.max(0, x0 - MARGIN), Math.max(0, y0 - MARGIN),
                    Math.min(w, x1 + MARGIN), Math.min(h, y1 + MARGIN));
        }
        return java.util.Arrays.copyOf(found, n);
    }

    /** 长条形 + 贴页边 = 阴影。两维都有界的矩形才是插图。 */
    private static boolean isBand(int x0, int y0, int x1, int y1, int w, int h) {
        int bw = x1 - x0;
        int bh = y1 - y0;
        if (bw <= 0 || bh <= 0) return false;
        boolean tall = bh >= h * BAND_LONG && bw <= w * BAND_SHORT
                && (x0 <= w * BAND_MARGIN || x1 >= w * (1 - BAND_MARGIN));
        boolean wide = bw >= w * BAND_LONG && bh <= h * BAND_SHORT
                && (y0 <= h * BAND_MARGIN || y1 >= h * (1 - BAND_MARGIN));
        return tall || wide;
    }

    /**
     * 暗带里的纸刷成 255。逐格取当地纸色（95 分位）再双线性插值，
     * 这样带内的渐变不会留下明暗台阶；笔画（远低于纸色）一个像素都不动。
     */
    static void whiten(GrayImage img, Band[] bands) {
        if (bands.length == 0) return;
        int w = img.width;
        int h = img.height;
        int cols = (w + CELL - 1) / CELL;
        int rows = (h + CELL - 1) / CELL;
        for (Band b : bands) {
            int bw = b.x1() - b.x0();
            int bh = b.y1() - b.y0();
            if (bw <= 0 || bh <= 0) continue;
            // 网格必须从暗带自己的左上角起算：错开半格就够让纸色取到隔壁格，
            // 在带边那种强渐变处直接判错，留下一条没刷白的竖条。
            int gw = (bw + CELL - 1) / CELL;
            int gh = (bh + CELL - 1) / CELL;
            int[] paper = new int[gw * gh];
            for (int ty = 0; ty < gh; ty++) {
                for (int tx = 0; tx < gw; tx++) {
                    int cx = b.x0() + tx * CELL;
                    int cy = b.y0() + ty * CELL;
                    // 格子在暗带外的那部分不能算进来：带边那一格如果掺进外面的亮纸，
                    // p95 会被抬到亮纸水平，门槛跟着抬高，带边就留一条既不白也不黑的缝。
                    paper[ty * gw + tx] = cellP95(img, cx, cy,
                            Math.min(b.x1(), cx + CELL), Math.min(b.y1(), cy + CELL));
                }
            }
            for (int y = b.y0(); y < b.y1(); y++) {
                int row = y * w;
                int cy = (y - b.y0()) / CELL;
                for (int x = b.x0(); x < b.x1(); x++) {
                    int v = img.data[row + x] & 0xFF;
                    if (v >= 240) continue;              // 已经是白纸
                    // 取最近格而不是插值：结果只有"是纸/不是纸"两档，插值反而会在
                    // 纸←→暗的交界处把门槛拉平，留一条既没刷白也没归一化干净的缝。
                    int cx = (x - b.x0()) / CELL;
                    int local = paper[cy * gw + cx];
                    if (local < MIN_PEAK) continue;      // 这块暗到没信息
                    if (v >= local * PAPER_FRAC) img.data[row + x] = (byte) 255;
                }
            }
        }
    }

    /**
     * 把完全落在暗带里的保护矩形摘掉：抬亮之后那片是白纸，
     * 不是照片，留着只会让纸上出现"没被净化"的灰块，灰尘点也剔不掉。
     *
     * <p>但"暗带里有真内容"是可能的（小插图、图标、条形码正好落在书脊阴影里）。
     * 这类矩形内部有明暗起伏，而阴影雾是一块平的灰，所以按 {@link #CONTENT_RANGE}
     * 再判一次：起伏够大的当内容留着，让正常流程保护它。
     */
    static PaperWhitener.Mask stripBands(GrayImage img, PaperWhitener.Mask mask, Band[] bands) {
        if (bands.length == 0 || mask.rectCount == 0) return mask;
        int count = mask.rectCount;
        int[] keep = new int[count * 4];
        int kept = 0;
        boolean[] photo = mask.photo.clone();
        for (int i = 0; i < count; i++) {
            int x0 = mask.rects[i * 4];
            int y0 = mask.rects[i * 4 + 1];
            int x1 = mask.rects[i * 4 + 2];
            int y1 = mask.rects[i * 4 + 3];
            boolean inside = false;
            long area = (long) Math.max(0, x1 - x0) * Math.max(0, y1 - y0);
            long covered = 0;
            for (Band b : bands) {
                long ix = Math.min(x1, b.x1()) - Math.max(x0, b.x0());
                long iy = Math.min(y1, b.y1()) - Math.max(y0, b.y0());
                if (ix > 0 && iy > 0) covered += ix * iy;
            }
            // 绝大部分落在暗带里就算雾——带边那一圈常常只探出几个像素，
            // 要求"完全在带内"会把它们全留下，纸上就多一圈没净化、也不剔灰的灰边。
            if (covered >= area * INSIDE_FRAC) inside = true;
            if (inside && range(img, x0, y0, x1, y1) >= CONTENT_RANGE) inside = false;
            if (!inside) {
                System.arraycopy(mask.rects, i * 4, keep, kept, 4);
                kept += 4;
                continue;
            }
            int tx0 = Math.max(0, x0 / PaperWhitener.TILE);
            int ty0 = Math.max(0, y0 / PaperWhitener.TILE);
            int tx1 = Math.min(mask.cols - 1, (x1 - 1) / PaperWhitener.TILE);
            int ty1 = Math.min(mask.rows - 1, (y1 - 1) / PaperWhitener.TILE);
            for (int ty = ty0; ty <= ty1; ty++) {
                for (int tx = tx0; tx <= tx1; tx++) photo[ty * mask.cols + tx] = false;
            }
        }
        if (kept == count * 4) return mask;
        int photoTiles = 0;
        for (boolean p : photo) if (p) photoTiles++;
        return new PaperWhitener.Mask(mask.cols, mask.rows, photo,
                java.util.Arrays.copyOf(keep, kept), kept / 4, photoTiles, mask.covered);
    }

    private static int[] cellP95(GrayImage img, int cols, int rows) {
        int[] out = new int[cols * rows];
        int[] hist = new int[256];
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                java.util.Arrays.fill(hist, 0);
                int x0 = tx * CELL;
                int y0 = ty * CELL;
                int x1 = Math.min(img.width, x0 + CELL);
                int y1 = Math.min(img.height, y0 + CELL);
                int cnt = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * img.width;
                    for (int x = x0; x < x1; x++) {
                        hist[img.data[row + x] & 0xFF]++;
                        cnt++;
                    }
                }
                out[ty * cols + tx] = cnt == 0 ? 255 : percentile(hist, cnt, 0.95);
            }
        }
        return out;
    }

    private static int cellP95(GrayImage img, int x0, int y0, int x1, int y1) {
        int[] hist = new int[256];
        int cnt = 0;
        for (int y = y0; y < y1; y++) {
            int row = y * img.width;
            for (int x = x0; x < x1; x++) {
                hist[img.data[row + x] & 0xFF]++;
                cnt++;
            }
        }
        return cnt == 0 ? 255 : percentile(hist, cnt, 0.95);
    }

    /** 矩形内 p95−p5，用来区分"平的阴影雾"和"有起伏的插图"。 */
    private static int range(GrayImage img, int x0, int y0, int x1, int y1) {
        int[] hist = new int[256];
        int cnt = 0;
        int lx = Math.max(0, x0);
        int ly = Math.max(0, y0);
        int hx = Math.min(img.width, x1);
        int hy = Math.min(img.height, y1);
        for (int y = ly; y < hy; y++) {
            int row = y * img.width;
            for (int x = lx; x < hx; x++) {
                hist[img.data[row + x] & 0xFF]++;
                cnt++;
            }
        }
        if (cnt == 0) return 0;
        return percentile(hist, cnt, 0.95) - percentile(hist, cnt, 0.05);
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
}