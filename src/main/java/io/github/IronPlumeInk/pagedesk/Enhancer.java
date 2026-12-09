package io.github.IronPlumeInk.pagedesk;

/**
 * 轻度增强：中值去斑点 + 带阈值的 USM 锐化。
 * 阈值很关键——只在真实边缘处增强，背景噪点不会被一起放大（原实现就栽在这里）。
 */
public final class Enhancer {

    private Enhancer() {
    }

    public static void median3x3(GrayImage img) {
        int w = img.width;
        int h = img.height;
        GrayImage out = new GrayImage(w, h);
        int[] win = new int[9];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            if (y == 0 || y == h - 1) {
                System.arraycopy(img.data, row, out.data, row, w);
                continue;
            }
            out.data[row] = img.data[row];
            out.data[row + w - 1] = img.data[row + w - 1];
            for (int x = 1; x < w - 1; x++) {
                int k = 0;
                int base = row - w + x - 1;
                for (int dy = 0; dy < 3; dy++) {
                    for (int dx = 0; dx < 3; dx++) {
                        win[k++] = img.data[base + dy * w + dx] & 0xFF;
                    }
                }
                // 9 元素插入排序取中位数
                for (int i = 1; i < 9; i++) {
                    int v = win[i];
                    int j = i - 1;
                    while (j >= 0 && win[j] > v) {
                        win[j + 1] = win[j];
                        j--;
                    }
                    win[j + 1] = v;
                }
                out.data[row + x] = (byte) win[4];
            }
        }
        System.arraycopy(out.data, 0, img.data, 0, img.data.length);
    }

    /** 可分离高斯 + 阈值化 USM；sigma 建议 1.0~1.5，amount 0.3~1.0。 */
    public static void unsharp(GrayImage img, double sigma, double amount, int threshold) {
        if (amount <= 0) return;
        int radius = Math.max(1, (int) Math.ceil(sigma * 3));
        double[] kernel = new double[2 * radius + 1];
        double norm = 0;
        for (int i = -radius; i <= radius; i++) {
            double v = Math.exp(-(i * i) / (2 * sigma * sigma));
            kernel[i + radius] = v;
            norm += v;
        }
        for (int i = 0; i < kernel.length; i++) kernel[i] /= norm;

        int w = img.width;
        int h = img.height;
        int[] tmp = new int[w * h];
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = img.data[i] & 0xFF;

        // 横向
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                double acc = 0;
                for (int k = -radius; k <= radius; k++) {
                    int xx = x + k;
                    if (xx < 0) xx = 0;
                    if (xx >= w) xx = w - 1;
                    acc += src[row + xx] * kernel[k + radius];
                }
                tmp[row + x] = (int) Math.round(acc);
            }
        }
        // 纵向 + 合成
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                double acc = 0;
                for (int k = -radius; k <= radius; k++) {
                    int yy = y + k;
                    if (yy < 0) yy = 0;
                    if (yy >= h) yy = h - 1;
                    acc += tmp[yy * w + x] * kernel[k + radius];
                }
                int blur = (int) Math.round(acc);
                int diff = src[row + x] - blur;
                int v = src[row + x];
                if (Math.abs(diff) >= threshold) {
                    v = (int) Math.round(v + amount * diff);
                }
                img.data[row + x] = (byte) GrayImage.clamp(v);
            }
        }
    }
}
