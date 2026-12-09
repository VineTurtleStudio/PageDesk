package io.github.IronPlumeInk.pagedesk;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.DataBufferUShort;

/**
 * 8 位灰度图，行主序，0=黑 255=白。
 * 用裸 byte[] 而不是 BufferedImage，避免 Java 色彩空间（线性灰度）带来的明暗偏移，
 * 也避免每次都走 getRGB 的逐像素开销。
 */
public final class GrayImage {

    public final int width;
    public final int height;
    public final byte[] data;

    public GrayImage(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("尺寸非法: " + width + "x" + height);
        this.width = width;
        this.height = height;
        this.data = new byte[width * height];
    }

    public GrayImage(int width, int height, byte[] data) {
        if (data.length != width * height) throw new IllegalArgumentException("缓冲区长度与尺寸不符");
        this.width = width;
        this.height = height;
        this.data = data;
    }

    public int get(int x, int y) {
        return data[y * width + x] & 0xFF;
    }

    public void set(int x, int y, int v) {
        data[y * width + x] = (byte) clamp(v);
    }

    public static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** 输入 BufferedImage 统一转成裸灰度：已是 8 位灰度时直接取样，否则按亮度加权。 */
    public static GrayImage from(BufferedImage src) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (src.getType() == BufferedImage.TYPE_BYTE_GRAY
                && src.getRaster().getDataBuffer() instanceof DataBufferByte db) {
            byte[] srcBytes = db.getData();
            byte[] copy = new byte[w * h];
            System.arraycopy(srcBytes, 0, copy, 0, w * h);
            return new GrayImage(w, h, copy);
        }
        // 16 位灰（扫描 TIFF/PNG 常见）：走 getRGB 会被线性->sRGB 抬亮中间调，
        // 直接取高字节才与原文件亮度一致。
        if (src.getType() == BufferedImage.TYPE_USHORT_GRAY
                && src.getRaster().getDataBuffer() instanceof DataBufferUShort db) {
            short[] s = db.getData();
            GrayImage out = new GrayImage(w, h);
            for (int i = 0; i < w * h; i++) {
                out.data[i] = (byte) ((s[i] & 0xFFFF) >> 8);
            }
            return out;
        }
        GrayImage out = new GrayImage(w, h);
        int[] argb = new int[w * h];
        src.getRGB(0, 0, w, h, argb, 0, w);
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            out.data[i] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
        }
        return out;
    }

    public BufferedImage toBufferedImage() {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        byte[] dest = ((DataBufferByte) img.getRaster().getDataBuffer()).getData();
        System.arraycopy(data, 0, dest, 0, data.length);
        return img;
    }

    /** 按整数倍做块平均降采样，返回 width/factor x height/factor。 */
    public GrayImage downscale(int factor) {
        if (factor <= 1) return this;
        int w2 = width / factor;
        int h2 = height / factor;
        if (w2 < 1 || h2 < 1) return this;
        GrayImage out = new GrayImage(w2, h2);
        for (int y = 0; y < h2; y++) {
            for (int x = 0; x < w2; x++) {
                int sum = 0;
                for (int dy = 0; dy < factor; dy++) {
                    int row = (y * factor + dy) * width + x * factor;
                    for (int dx = 0; dx < factor; dx++) {
                        sum += data[row + dx] & 0xFF;
                    }
                }
                out.data[y * w2 + x] = (byte) (sum / (factor * factor));
            }
        }
        return out;
    }

    /** 最近邻缩放到指定宽度，用于背景估计的粗网格上采样前的准备。 */
    public GrayImage resizeBilinear(int newWidth, int newHeight) {
        GrayImage out = new GrayImage(newWidth, newHeight);
        double sx = (double) (width - 1) / Math.max(1, newWidth - 1);
        double sy = (double) (height - 1) / Math.max(1, newHeight - 1);
        for (int y = 0; y < newHeight; y++) {
            double fy = y * sy;
            int y0 = (int) fy;
            int y1 = Math.min(y0 + 1, height - 1);
            double wy = fy - y0;
            for (int x = 0; x < newWidth; x++) {
                double fx = x * sx;
                int x0 = (int) fx;
                int x1 = Math.min(x0 + 1, width - 1);
                double wx = fx - x0;
                double v00 = data[y0 * width + x0] & 0xFF;
                double v10 = data[y0 * width + x1] & 0xFF;
                double v01 = data[y1 * width + x0] & 0xFF;
                double v11 = data[y1 * width + x1] & 0xFF;
                double v = (v00 * (1 - wx) + v10 * wx) * (1 - wy)
                        + (v01 * (1 - wx) + v11 * wx) * wy;
                out.data[y * newWidth + x] = (byte) clamp((int) Math.round(v));
            }
        }
        return out;
    }

    /** 大津法阈值；返回 0..255。 */
    public int otsuThreshold() {
        int[] hist = new int[256];
        for (byte b : data) hist[b & 0xFF]++;
        int total = data.length;
        long sum = 0;
        for (int i = 0; i < 256; i++) sum += (long) i * hist[i];
        long sumB = 0;
        int wB = 0;
        double maxVar = -1;
        int best = 128;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) continue;
            int wF = total - wB;
            if (wF == 0) break;
            sumB += (long) t * hist[t];
            double mB = (double) sumB / wB;
            double mF = (double) (sum - sumB) / wF;
            double between = (double) wB * wF * (mB - mF) * (mB - mF);
            if (between > maxVar) {
                maxVar = between;
                best = t;
            }
        }
        return best;
    }
}
