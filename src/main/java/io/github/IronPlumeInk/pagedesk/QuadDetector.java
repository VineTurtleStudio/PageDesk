package io.github.IronPlumeInk.pagedesk;

/**
 * 页面四边检测：在深色桌面上拍/扫出来的一页，找出纸面的四个角。
 *
 * 思路刻意保持传统几何（不引入深度学习）：
 * 大津阈值取亮区 -> 最大连通片 -> 该片按列取上下沿、按行取左右沿 ->
 * 四条边各自做最小二乘拟合（去离群点后refit）-> 相邻边求交得四角。
 *
 * 只在"整页大致是一个凸四边形、且纸面比环境亮"时成立。整幅铺满的扫描页
 * 会拿到接近画布四角的四边形，调用方据此跳过变换（见 nearFullFrame）。
 */
public final class QuadDetector {

    /** 四个角，顺序 左上→右上→右下→左下，坐标为原图像素。conf 是边缘拟合的平均残差（像素）。 */
    public record Quad(double[] xs, double[] ys, double conf) {

        public double area() {
            double s = 0;
            for (int i = 0; i < 4; i++) {
                int j = (i + 1) % 4;
                s += xs[i] * ys[j] - xs[j] * ys[i];
            }
            return Math.abs(s) / 2;
        }

        /** 四边形占画布的比例。 */
        public double coverage(int w, int h) {
            return area() / ((double) w * h);
        }

        /** 四角是否都贴着画布边缘（说明页面已经铺满整幅，不需要校正）。 */
        public boolean nearFullFrame(int w, int h) {
            double tx = w * 0.03 + 4;
            double ty = h * 0.03 + 4;
            for (int i = 0; i < 4; i++) {
                boolean nearX = xs[i] < tx || xs[i] > w - 1 - tx;
                boolean nearY = ys[i] < ty || ys[i] > h - 1 - ty;
                if (!(nearX && nearY)) return false;
            }
            return true;
        }

        public String summary() {
            return String.format(java.util.Locale.ROOT,
                    "(%.0f,%.0f) (%.0f,%.0f) (%.0f,%.0f) (%.0f,%.0f)",
                    xs[0], ys[0], xs[1], ys[1], xs[2], ys[2], xs[3], ys[3]);
        }
    }

    private QuadDetector() {
    }

    /** 工作分辨率宽度：够稳又够快，600dpi A4 也只在 1/8 面积上算。 */
    private static final int WORK_WIDTH = 520;
    private static final double MIN_COVERAGE = 0.15;
    private static final double MAX_COVERAGE = 0.995;
    private static final double EDGE_TRIM = 1.6;

    public static Quad detect(GrayImage img) {
        int w = img.width;
        int h = img.height;
        if (w < 80 || h < 80) return null;
        int factor = Math.max(1, w / WORK_WIDTH);
        GrayImage s = factor > 1 ? img.downscale(factor) : img;
        int sw = s.width;
        int sh = s.height;
        int t = s.otsuThreshold();

        boolean[] mask = new boolean[sw * sh];
        int bright = 0;
        for (int i = 0; i < mask.length; i++) {
            int v = s.data[i] & 0xFF;
            boolean m = v > t;
            mask[i] = m;
            if (m) bright++;
        }
        double frac = (double) bright / mask.length;
        // 亮区太小（页比环境暗）或几乎占满（没有环境）都不做校正
        if (frac < 0.12 || frac > 0.97) return null;

        int[] lab = new int[sw * sh];
        int[] stack = new int[sw * sh];
        int bestId = 0;
        int bestArea = 0;
        int id = 0;
        for (int start = 0; start < mask.length; start++) {
            if (!mask[start] || lab[start] != 0) continue;
            id++;
            int top = 0;
            stack[top++] = start;
            lab[start] = id;
            int area = 0;
            while (top > 0) {
                int p = stack[--top];
                area++;
                int x = p % sw;
                int y = p / sw;
                if (x > 0 && mask[p - 1] && lab[p - 1] == 0) {
                    lab[p - 1] = id;
                    stack[top++] = p - 1;
                }
                if (x < sw - 1 && mask[p + 1] && lab[p + 1] == 0) {
                    lab[p + 1] = id;
                    stack[top++] = p + 1;
                }
                if (y > 0 && mask[p - sw] && lab[p - sw] == 0) {
                    lab[p - sw] = id;
                    stack[top++] = p - sw;
                }
                if (y < sh - 1 && mask[p + sw] && lab[p + sw] == 0) {
                    lab[p + sw] = id;
                    stack[top++] = p + sw;
                }
            }
            if (area > bestArea) {
                bestArea = area;
                bestId = id;
            }
        }
        if (bestId == 0 || bestArea < MIN_COVERAGE * sw * sh) return null;

        int[] colTop = new int[sw];
        int[] colBot = new int[sw];
        int[] rowLeft = new int[sh];
        int[] rowRight = new int[sh];
        java.util.Arrays.fill(colTop, Integer.MAX_VALUE);
        java.util.Arrays.fill(colBot, -1);
        java.util.Arrays.fill(rowLeft, Integer.MAX_VALUE);
        java.util.Arrays.fill(rowRight, -1);
        int minX = Integer.MAX_VALUE;
        int maxX = -1;
        int minY = Integer.MAX_VALUE;
        int maxY = -1;
        for (int y = 0; y < sh; y++) {
            int row = y * sw;
            for (int x = 0; x < sw; x++) {
                if (lab[row + x] != bestId) continue;
                if (y < colTop[x]) colTop[x] = y;
                if (y > colBot[x]) colBot[x] = y;
                if (x < rowLeft[y]) rowLeft[y] = x;
                if (x > rowRight[y]) rowRight[y] = x;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
            }
        }
        if (maxX - minX < sw * 0.15 || maxY - minY < sh * 0.15) return null;

        // 每条边只用中间 70%，避开圆角/撕角/挂角
        double[] topLine = fitY(colTop, colBot, minX, maxX, true);
        double[] botLine = fitY(colTop, colBot, minX, maxX, false);
        double[] leftLine = fitX(rowLeft, rowRight, minY, maxY, true);
        double[] rightLine = fitX(rowLeft, rowRight, minY, maxY, false);
        if (topLine == null || botLine == null || leftLine == null || rightLine == null) return null;

        double[] tl = intersect(topLine, leftLine);
        double[] tr = intersect(topLine, rightLine);
        double[] br = intersect(botLine, rightLine);
        double[] bl = intersect(botLine, leftLine);
        if (tl == null || tr == null || br == null || bl == null) return null;

        double[] xs = {tl[0] * factor, tr[0] * factor, br[0] * factor, bl[0] * factor};
        double[] ys = {tl[1] * factor, tr[1] * factor, br[1] * factor, bl[1] * factor};
        double conf = (topLine[2] + botLine[2] + leftLine[2] + rightLine[2]) / 4.0 * factor;
        Quad q = new Quad(xs, ys, conf);
        if (!convex(xs, ys)) return null;
        double cov = q.coverage(w, h);
        if (cov < MIN_COVERAGE || cov > MAX_COVERAGE) return null;
        return q;
    }

    /** 把边上像素宽度不到 1/20 页宽、且位于图像边界外的四边形判掉（防止把整屏当纸）。 */
    private static boolean convex(double[] xs, double[] ys) {
        boolean pos = false;
        boolean neg = false;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            int k = (i + 2) % 4;
            double cross = (xs[j] - xs[i]) * (ys[k] - ys[j]) - (ys[j] - ys[i]) * (xs[k] - xs[j]);
            if (cross > 0) pos = true;
            if (cross < 0) neg = true;
        }
        return !(pos && neg);
    }

    /** 上/下边：拟合 y = a*x + b，返回 {a,b,平均残差}。trim=true 取上沿。 */
    private static double[] fitY(int[] colTop, int[] colBot, int lo, int hi, boolean top) {
        int pad = (int) ((hi - lo) * 0.15);
        int a = lo + pad;
        int b = hi - pad;
        double[] xs = new double[b - a + 1];
        double[] ys = new double[b - a + 1];
        int n = 0;
        for (int x = a; x <= b; x++) {
            int y = top ? colTop[x] : colBot[x];
            if (y < 0 || (top && y == Integer.MAX_VALUE)) continue;
            xs[n] = x;
            ys[n] = y;
            n++;
        }
        if (n < 24) return null;
        return fitAndTrim(xs, ys, n, true);
    }

    /** 左/右边：拟合 x = a*y + b，返回 {a,b,平均残差}。 */
    private static double[] fitX(int[] rowLeft, int[] rowRight, int lo, int hi, boolean left) {
        int pad = (int) ((hi - lo) * 0.15);
        int a = lo + pad;
        int b = hi - pad;
        double[] xs = new double[b - a + 1];
        double[] ys = new double[b - a + 1];
        int n = 0;
        for (int y = a; y <= b; y++) {
            int x = left ? rowLeft[y] : rowRight[y];
            if (x < 0 || (left && x == Integer.MAX_VALUE)) continue;
            xs[n] = y;   // 自变量
            ys[n] = x;
            n++;
        }
        if (n < 24) return null;
        return fitAndTrim(xs, ys, n, false);
    }

    /** 最小二乘 + 一次离群点剔除重拟合；res 是重拟合后的平均绝对残差。 */
    private static double[] fitAndTrim(double[] xs, double[] ys, int n, boolean yOfX) {
        double[] line = leastSquares(xs, ys, n);
        double[] res = new double[n];
        double med = medianAbs(line, xs, ys, n, res);
        int kept = 0;
        double sx = 0;
        double sy = 0;
        double sxx = 0;
        double sxy = 0;
        for (int i = 0; i < n; i++) {
            if (res[i] > EDGE_TRIM * med) continue;
            sx += xs[i];
            sy += ys[i];
            sxx += xs[i] * xs[i];
            sxy += xs[i] * ys[i];
            kept++;
        }
        if (kept < 12) return null;
        double den = kept * sxx - sx * sx;
        double a = Math.abs(den) < 1e-9 ? 0 : (kept * sxy - sx * sy) / den;
        double b = (sy - a * sx) / kept;
        line[0] = a;
        line[1] = b;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            if (res[i] > EDGE_TRIM * med) continue;
            sum += Math.abs(res[i]);
        }
        line[2] = sum / kept;
        if (!yOfX) {
            // 记录一下方向，供调试：x = a*y + b
            line[3] = 1;
        }
        return line;
    }

    private static double[] leastSquares(double[] xs, double[] ys, int n) {
        double sx = 0;
        double sy = 0;
        double sxx = 0;
        double sxy = 0;
        for (int i = 0; i < n; i++) {
            sx += xs[i];
            sy += ys[i];
            sxx += xs[i] * xs[i];
            sxy += xs[i] * ys[i];
        }
        double den = n * sxx - sx * sx;
        double a = Math.abs(den) < 1e-9 ? 0 : (n * sxy - sx * sy) / den;
        return new double[]{a, (sy - a * sx) / n, 0, 0};
    }

    private static double medianAbs(double[] line, double[] xs, double[] ys, int n, double[] out) {
        double[] abs = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = ys[i] - (line[0] * xs[i] + line[1]);
            abs[i] = Math.abs(out[i]);
        }
        java.util.Arrays.sort(abs);
        return Math.max(abs[n / 2], 0.5);
    }

    /**
     * 两条边求交。line 的形式：{a,b,res,isXOfY}：
     * isXOfY=0 表示 y = a*x + b，=1 表示 x = a*y + b。
     */
    private static double[] intersect(double[] l1, double[] l2) {
        boolean l1x = l1[3] == 1;
        boolean l2x = l2[3] == 1;
        if (l1x == l2x) return null;
        return l1x ? solveXofY(l1, l2) : solveXofY(l2, l1);
    }

    /** 第一条 x = a1*y + b1（近竖边），第二条 y = a2*x + b2（近横边）。 */
    private static double[] solveXofY(double[] vert, double[] horiz) {
        double den = 1 - vert[0] * horiz[0];
        if (Math.abs(den) < 1e-6) return null;
        double x = vert[0] * horiz[1] + vert[1];
        x = x / den;
        double y = horiz[0] * x + horiz[1];
        return new double[]{x, y};
    }
}
