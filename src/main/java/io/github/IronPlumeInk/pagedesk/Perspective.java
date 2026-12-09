package io.github.IronPlumeInk.pagedesk;

/**
 * 四点透视校正：把检测到的纸张四边形拉回正矩形。
 *
 * 做法是"逆映射 + 双线性采样"：解出单位正方形到四边形的 3x3 单应矩阵 H，
 * 于是输出像素的归一化坐标 (u,v) 直接经 H 得到原图坐标——不用求逆矩阵。
 * 输出尺寸取四边形两组对边的较长者，尽量不丢内容；放大比例自带抗锯齿。
 *
 * 这是手机拍照页与带梯形变形的扫描页最缺的一步：只转角度(纠斜)消不掉梯形。
 */
public final class Perspective {

    private Perspective() {
    }

    /** @return 拉正后的页图；四边形退化时返回 null。 */
    public static GrayImage warp(GrayImage src, QuadDetector.Quad q) {
        double[] xs = q.xs();
        double[] ys = q.ys();
        double top = dist(xs[0], ys[0], xs[1], ys[1]);
        double bottom = dist(xs[3], ys[3], xs[2], ys[2]);
        double left = dist(xs[0], ys[0], xs[3], ys[3]);
        double right = dist(xs[1], ys[1], xs[2], ys[2]);
        int outW = (int) Math.round(Math.max(top, bottom));
        int outH = (int) Math.round(Math.max(left, right));
        if (outW < 32 || outH < 32) return null;
        // 拉完变成极端长条说明四边形不成页（可能只圈到了页的一半或一条边）
        double aspect = (double) outW / outH;
        if (aspect > 2.2 || aspect < 0.45) return null;

        double[][] h = squareToQuad(q);
        if (h == null) return null;

        GrayImage out = new GrayImage(outW, outH);
        int border = Rotator.borderLevel(src);
        double sw = src.width;
        double sh = src.height;
        for (int y = 0; y < outH; y++) {
            double v = outH > 1 ? (double) y / (outH - 1) : 0.5;
            int row = y * outW;
            for (int x = 0; x < outW; x++) {
                double u = outW > 1 ? (double) x / (outW - 1) : 0.5;
                double den = h[2][0] * u + h[2][1] * v + 1;
                if (Math.abs(den) < 1e-9) {
                    out.data[row + x] = (byte) border;
                    continue;
                }
                double sx = (h[0][0] * u + h[0][1] * v + h[0][2]) / den;
                double sy = (h[1][0] * u + h[1][1] * v + h[1][2]) / den;
                if (sx < 0 || sy < 0 || sx > sw - 1 || sy > sh - 1) {
                    out.data[row + x] = (byte) border;
                    continue;
                }
                out.data[row + x] = (byte) sample(src, sx, sy);
            }
        }
        return out;
    }

    /** 双线性采样，边界内缩半像素。 */
    private static int sample(GrayImage img, double x, double y) {
        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int x1 = Math.min(x0 + 1, img.width - 1);
        int y1 = Math.min(y0 + 1, img.height - 1);
        double wx = x - x0;
        double wy = y - y0;
        int i00 = img.data[y0 * img.width + x0] & 0xFF;
        int i10 = img.data[y0 * img.width + x1] & 0xFF;
        int i01 = img.data[y1 * img.width + x0] & 0xFF;
        int i11 = img.data[y1 * img.width + x1] & 0xFF;
        double top = i00 * (1 - wx) + i10 * wx;
        double bottom = i01 * (1 - wx) + i11 * wx;
        return GrayImage.clamp((int) Math.round(top * (1 - wy) + bottom * wy));
    }

    private static double dist(double x0, double y0, double x1, double y1) {
        double dx = x1 - x0;
        double dy = y1 - y0;
        return Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * 解单位正方形 (0,0)(1,0)(1,1)(0,1) -> 四边形的单应矩阵。
     * 经典 8 元线性方程组 + 部分主元高斯消元，坐标系 h[行][列]。
     */
    private static double[][] squareToQuad(QuadDetector.Quad q) {
        double[] xs = q.xs();
        double[] ys = q.ys();
        double[] us = {0, 1, 1, 0};
        double[] vs = {0, 0, 1, 1};
        double[][] m = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double u = us[i];
            double v = vs[i];
            double X = xs[i];
            double Y = ys[i];
            m[2 * i][0] = u;
            m[2 * i][1] = v;
            m[2 * i][2] = 1;
            m[2 * i][6] = -u * X;
            m[2 * i][7] = -v * X;
            m[2 * i][8] = X;
            m[2 * i + 1][3] = u;
            m[2 * i + 1][4] = v;
            m[2 * i + 1][5] = 1;
            m[2 * i + 1][6] = -u * Y;
            m[2 * i + 1][7] = -v * Y;
            m[2 * i + 1][8] = Y;
        }
        for (int col = 0; col < 8; col++) {
            int pivot = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(m[r][col]) > Math.abs(m[pivot][col])) pivot = r;
            }
            if (Math.abs(m[pivot][col]) < 1e-12) return null;
            double[] tmp = m[col];
            m[col] = m[pivot];
            m[pivot] = tmp;
            double pv = m[col][col];
            for (int c = col; c < 9; c++) m[col][c] /= pv;
            for (int r = 0; r < 8; r++) {
                if (r == col) continue;
                double f = m[r][col];
                if (f == 0) continue;
                for (int c = col; c < 9; c++) m[r][c] -= f * m[col][c];
            }
        }
        double[][] h = new double[3][3];
        for (int i = 0; i < 8; i++) h[i / 3][i % 3] = m[i][8];
        h[2][2] = 1;
        return h;
    }
}
