package io.github.IronPlumeInk.pagedesk;

/**
 * 双线性旋转，角度以屏幕坐标顺时针为正（y 轴向下）。
 * 画布按旋转后的包围盒放大，四周用页边纸色填充（而不是纯白），
 * 避免在灰度纸面上出现一圈高亮边框——那对版面分析是干扰。
 *
 * 为支持"OCR 坐标映射回原页"，这里只做刚性变换（旋转 + 平移），
 * 不做缩放：输出像素与输入像素一一对应，坐标换算见 README。
 */
public final class Rotator {

    private Rotator() {
    }

    public static GrayImage rotate(GrayImage src, double angleDeg) {
        return rotate(src, angleDeg, 255);
    }

    public static GrayImage rotate(GrayImage src, double angleDeg, int fill) {
        if (Math.abs(angleDeg) < 0.01) return src;

        double a = Math.toRadians(angleDeg);
        double cos = Math.cos(a);
        double sin = Math.sin(a);

        int w = src.width;
        int h = src.height;
        int outW = (int) Math.ceil(Math.abs(w * cos) + Math.abs(h * sin));
        int outH = (int) Math.ceil(Math.abs(w * sin) + Math.abs(h * cos));
        GrayImage out = new GrayImage(outW, outH);

        double cx = w / 2.0;
        double cy = h / 2.0;
        double ocx = outW / 2.0;
        double ocy = outH / 2.0;

        // 目标 -> 源 的逆映射：M^T，其中 M = [[cos,-sin],[sin,cos]]
        for (int yd = 0; yd < outH; yd++) {
            double dy = yd + 0.5 - ocy;
            double rowBaseX = cos * (0.5 - ocx) + sin * dy + cx;
            double rowBaseY = -sin * (0.5 - ocx) + cos * dy + cy;
            int rowOff = yd * outW;
            for (int xd = 0; xd < outW; xd++) {
                out.data[rowOff + xd] = (byte) sampleBilinear(src,
                        rowBaseX + cos * xd, rowBaseY - sin * xd, fill);
            }
        }
        return out;
    }

    /** 页边一圈的典型亮度，用作旋转填充色与"纸面"参考。 */
    public static int borderLevel(GrayImage img) {
        int band = Math.max(2, Math.min(img.width, img.height) / 60);
        int[] hist = new int[256];
        int count = 0;
        for (int y = 0; y < img.height; y += 2) {
            int row = y * img.width;
            boolean edgeRow = y < band || y >= img.height - band;
            for (int x = 0; x < img.width; x += 2) {
                if (edgeRow || x < band || x >= img.width - band) {
                    hist[img.data[row + x] & 0xFF]++;
                    count++;
                }
            }
        }
        if (count == 0) return 255;
        long target = count / 2;
        long acc = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= target) return v;
        }
        return 255;
    }

    /** 越界填 fill，避免旋转后出现黑边/白框。 */
    private static int sampleBilinear(GrayImage img, double x, double y, int fill) {
        if (x < 0 || y < 0 || x >= img.width - 1 || y >= img.height - 1) {
            if (x <= -1 || y <= -1 || x >= img.width || y >= img.height) return fill;
            // 落在最后一个像素内部：夹紧取整点，避免 +1 越界
            int xi = (int) Math.max(0, Math.min(x, img.width - 1));
            int yi = (int) Math.max(0, Math.min(y, img.height - 1));
            return img.data[yi * img.width + xi] & 0xFF;
        }
        int x0 = (int) x;
        int y0 = (int) y;
        double fx = x - x0;
        double fy = y - y0;
        int off00 = y0 * img.width + x0;
        double v00 = img.data[off00] & 0xFF;
        double v10 = img.data[off00 + 1] & 0xFF;
        int off01 = off00 + img.width;
        double v01 = img.data[off01] & 0xFF;
        double v11 = img.data[off01 + 1] & 0xFF;
        double v = (v00 * (1 - fx) + v10 * fx) * (1 - fy) + (v01 * (1 - fx) + v11 * fx) * fy;
        return (int) Math.round(v);
    }
}
