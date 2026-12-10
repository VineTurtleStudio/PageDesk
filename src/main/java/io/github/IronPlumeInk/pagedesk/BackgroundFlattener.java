package io.github.IronPlumeInk.pagedesk;

/**
 * 底色压平：估计"纸面"局部亮度，再做除法归一化。
 *
 * 步骤：块平均降采样 -> 局部最大值（可分离膨胀）得到背景 -> 双线性放大 -> out = 255*in/bg。
 * 相比阈值二值化，除法保留了文字的灰度边缘，这正是 OCR 需要的。
 *
 * 注意：本方法假定整页是"纸 + 墨"。含大面积照片/插图的页面不要调用——
 * 渐变会被当成脏纸底除成一片白，照片内容不可恢复。该判断由调用方（Pipeline）负责。
 */
public final class BackgroundFlattener {

    private BackgroundFlattener() {
    }

    /**
     * 逐像素混合：拿到压平前的原值和压平后的值，返回该像素最终写回的值。
     * 图文混排页用它把图块像素原样盖回来——不必再额外存一份整页副本。
     */
    @FunctionalInterface
    public interface Blend {
        int blend(int x, int y, int original, int flattened);
    }

    /** 逐像素算子：给原值和"这一带纸底有多亮"，返回写回值。 */
    @FunctionalInterface
    interface PaperOp {
        int apply(int x, int y, int original, int paper);
    }

    /** 粗网格上的局部纸底：块平均降采样后取局部最大值（纸是这一带最亮的东西）。 */
    static GrayImage paperField(GrayImage coarse, int divisor) {
        int radius = Math.max(1, coarse.width / divisor);
        return toImage(maxFilter(coarse, radius), coarse.width, coarse.height);
    }

    /**
     * 把粗网格纸底双线性放大，逐像素交给 op。
     * 逐行插值、不生成整页背景图，600dpi A4 单页省下约 70MB 临时内存。
     */
    static void normalize(GrayImage img, GrayImage field, PaperOp op) {
        int w = img.width;
        int h = img.height;
        int cw = field.width;
        int ch = field.height;
        int[] x0i = new int[w];
        int[] x1i = new int[w];
        double[] xw = new double[w];
        for (int x = 0; x < w; x++) {
            double gx = (w > 1) ? (double) x / (w - 1) * (cw - 1) : 0;
            int i0 = (int) gx;
            x0i[x] = i0;
            x1i[x] = Math.min(i0 + 1, cw - 1);
            xw[x] = gx - i0;
        }
        byte[] bg = field.data;
        for (int y = 0; y < h; y++) {
            double gy = (h > 1) ? (double) y / (h - 1) * (ch - 1) : 0;
            int y0 = (int) gy;
            int y1 = Math.min(y0 + 1, ch - 1);
            double wy = gy - y0;
            int r0 = y0 * cw;
            int r1 = y1 * cw;
            int rowOff = y * w;
            for (int x = 0; x < w; x++) {
                int a0 = bg[r0 + x0i[x]] & 0xFF;
                int a1 = bg[r0 + x1i[x]] & 0xFF;
                int b0 = bg[r1 + x0i[x]] & 0xFF;
                int b1 = bg[r1 + x1i[x]] & 0xFF;
                double top = a0 * (1 - xw[x]) + a1 * xw[x];
                double bottom = b0 * (1 - xw[x]) + b1 * xw[x];
                int paper = (int) Math.round(top * (1 - wy) + bottom * wy);
                int v = img.data[rowOff + x] & 0xFF;
                img.data[rowOff + x] = (byte) GrayImage.clamp(op.apply(x, y, v, paper));
            }
        }
    }

    /** @return 是否真的执行了压平（偏暗页/均匀页会被跳过） */
    public static boolean flatten(GrayImage img) {
        return flatten(img, false, null);
    }

    /**
     * @param force true 时跳过"整页偏暗 / 几乎均匀 / 中间调为主"的三道否决。
     *              图文混排页要压纸底但保住照片，由 {@link PaperWhitener} 用区块掩膜调这个版本。
     * @param blend 非空时像素值交给它决定（原值/压平值都由它拿），否则直接写压平值。
     * @return 是否真的执行了压平
     */
    public static boolean flatten(GrayImage img, boolean force, Blend blend) {
        GrayImage coarse = img.downscale(8);
        if (coarse.width < 8 || coarse.height < 8) return false;

        long sum = 0;
        for (byte b : coarse.data) sum += b & 0xFF;
        double mean = (double) sum / coarse.data.length;
        double var = 0;
        for (byte b : coarse.data) {
            double d = (b & 0xFF) - mean;
            var += d * d;
        }
        double std = Math.sqrt(var / coarse.data.length);

        if (!force) {
            // 整页偏暗说明是照片或黑底扫描，压平会把画面毁掉
            if (mean < 120) return false;
            // 背景本来就均匀，没必要动
            if (std < 4) return false;
            // 中位数远低于高分位，说明整页以中间调为主（整版插图/封面），不是"纸+墨"结构
            int[] hist = new int[256];
            for (byte b : coarse.data) hist[b & 0xFF]++;
            int median = percentile(hist, coarse.data.length, 0.50);
            int p90 = percentile(hist, coarse.data.length, 0.90);
            if (p90 - median > 40) return false;
        }
        if (mean < 40) return false;

        GrayImage background = paperField(coarse, 40);
        normalize(img, background, (x, y, v, paper) -> {
            int den = Math.max(paper, 96);
            // 增益上限 1.6：极暗页强行拉到纯白会把淡墨笔画一起抬没，
            // 那样 OCR 反而漏字，宁可留一点灰底。
            int gain = Math.min(MAX_GAIN_Q, (255 << 8) / den);
            int flat = GrayImage.clamp((v * gain + 128) >> 8);
            return blend != null ? GrayImage.clamp(blend.blend(x, y, v, flat)) : flat;
        });
        return true;
    }

    /** 增益上限的定点表示：1.6 倍。 */
    private static final int MAX_GAIN_Q = 410;

    /** 可分离的局部最大值：先横后纵，复杂度 O(r*W*H)。 */
    private static int[] maxFilter(GrayImage img, int radius) {
        int w = img.width;
        int h = img.height;
        int[] tmp = new int[w * h];
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int best = 0;
                int from = Math.max(0, x - radius);
                int to = Math.min(w - 1, x + radius);
                for (int xx = from; xx <= to; xx++) {
                    int v = img.data[row + xx] & 0xFF;
                    if (v > best) best = v;
                }
                tmp[row + x] = best;
            }
        }
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                int best = 0;
                int from = Math.max(0, y - radius);
                int to = Math.min(h - 1, y + radius);
                for (int yy = from; yy <= to; yy++) {
                    int v = tmp[yy * w + x];
                    if (v > best) best = v;
                }
                out[y * w + x] = best;
            }
        }
        return out;
    }

    private static GrayImage toImage(int[] values, int w, int h) {
        GrayImage img = new GrayImage(w, h);
        for (int i = 0; i < values.length; i++) {
            img.data[i] = (byte) GrayImage.clamp(values[i]);
        }
        return img;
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
