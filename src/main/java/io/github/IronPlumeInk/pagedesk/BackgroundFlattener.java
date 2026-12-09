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

    /** @return 是否真的执行了压平（偏暗页/均匀页会被跳过） */
    public static boolean flatten(GrayImage img) {
        GrayImage coarse = img.downscale(8);
        if (coarse.width < 8 || coarse.height < 8) return false;

        long sum = 0;
        for (byte b : coarse.data) sum += b & 0xFF;
        double mean = (double) sum / coarse.data.length;
        // 整页偏暗说明是照片或黑底扫描，压平会把画面毁掉
        if (mean < 120) return false;

        double var = 0;
        for (byte b : coarse.data) {
            double d = (b & 0xFF) - mean;
            var += d * d;
        }
        double std = Math.sqrt(var / coarse.data.length);
        // 背景本来就均匀，没必要动
        if (std < 4) return false;

        // 中位数远低于高分位，说明整页以中间调为主（整版插图/封面），不是"纸+墨"结构
        int[] hist = new int[256];
        for (byte b : coarse.data) hist[b & 0xFF]++;
        int median = percentile(hist, coarse.data.length, 0.50);
        int p90 = percentile(hist, coarse.data.length, 0.90);
        if (p90 - median > 40) return false;

        int radius = Math.max(1, coarse.width / 40);
        GrayImage background = toImage(maxFilter(coarse, radius), coarse.width, coarse.height)
                .resizeBilinear(img.width, img.height);

        for (int i = 0; i < img.data.length; i++) {
            int v = img.data[i] & 0xFF;
            int b = background.data[i] & 0xFF;
            int den = Math.max(b, 96);
            // 增益上限 1.6：极暗页强行拉到纯白会把淡墨笔画一起抬没，
            // 那样 OCR 反而漏字，宁可留一点灰底。
            int gain = Math.min(MAX_GAIN_Q, (255 << 8) / den);
            img.data[i] = (byte) GrayImage.clamp((v * gain + 128) >> 8);
        }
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
