package io.github.IronPlumeInk.pagedesk;

/**
 * 纠斜角度估计：Postl 的「行投影差分平方和」法（Leptonica / OCRmyPDF 使用的同一思路）。
 *
 * 原理：按候选角度对图像做垂直剪切，让同一行文字的像素落到同一"栅格行"上；
 * 以相邻行投影之差的平方和作为分数。文字行与栅格对齐时，行投影呈尖锐的峰谷交替，
 * 分数最大。先在 ±maxAngle 内粗扫，再在极值附近细化，全程不旋转整页。
 *
 * 返回的角度采用「屏幕坐标顺时针为正」，可直接交给 {@link Rotator} 旋转校正。
 */
public final class SkewEstimator {

    public record Result(double angleDeg, double confidence, double peakStrength, double peakPerInk,
                         double structure, boolean reliable, double inkRatio) {
        public static Result skip(double inkRatio) {
            return new Result(0, 0, 0, 0, 0, false, inkRatio);
        }
    }

    /** 墨迹占比合理区间：太少无法判断，太多说明是照片/深色页。 */
    private static final double MIN_INK = 0.004;
    private static final double MAX_INK = 0.55;
    /**
     * 峰值必须明显高于扫描均值，否则宁可不动。
     * 另需归一化峰强：差分平方和随墨迹点数平方增长，除掉 n² 后才有跨页可比性——
     * 这是"文字页"和"噪声/照片页"真正的区分点。
     */
    private static final double MIN_CONFIDENCE = 3.0;
    /**
     * 每个墨迹点分摊到的峰值分数。实测：文字页 1.5~3.8，整页插图/纹理页 <0.7。
     * 取 1.1 留出双向余量——宁可漏转一页，也不要凭空把插图画歪。
     */
    private static final double MIN_PEAK_PER_INK = 1.1;

    public static Result estimate(GrayImage src, double maxAngleDeg) {
        return estimate(src, maxAngleDeg, 4);
    }

    public static Result estimate(GrayImage src, double maxAngleDeg, int downscale) {
        Ink ink = prepare(src, downscale);
        if (ink == null) return Result.skip(0);
        if (ink.ratio < MIN_INK || ink.ratio > MAX_INK) return Result.skip(ink.ratio);

        double coarseStep = Math.max(0.1, maxAngleDeg / 20.0);
        double bestAngle = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        double sum = 0;
        int count = 0;

        for (double a = -maxAngleDeg; a <= maxAngleDeg + 1e-9; a += coarseStep) {
            double s = ink.score(a);
            sum += s;
            count++;
            if (s > bestScore) {
                bestScore = s;
                bestAngle = a;
            }
        }
        double coarseMean = sum / Math.max(1, count);

        double fineStep = coarseStep / 10.0;
        double fineBestAngle = bestAngle;
        double fineBestScore = bestScore;
        for (double a = bestAngle - coarseStep; a <= bestAngle + coarseStep + 1e-9; a += fineStep) {
            double s = ink.score(a);
            if (s > fineBestScore) {
                fineBestScore = s;
                fineBestAngle = a;
            }
        }

        double confidence = fineBestScore / Math.max(1.0, coarseMean);
        double peakStrength = fineBestScore / Math.max(1.0, (double) ink.n * ink.n);
        double peakPerInk = fineBestScore / Math.max(1.0, ink.n);
        double structure = ink.structure(fineBestAngle);
        boolean atBoundary = Math.abs(fineBestAngle) >= maxAngleDeg - coarseStep - 1e-9;
        boolean reliable = confidence >= MIN_CONFIDENCE && peakPerInk >= MIN_PEAK_PER_INK && !atBoundary;

        return new Result(round2(fineBestAngle), confidence, peakStrength, peakPerInk, structure,
                reliable, ink.ratio);
    }

    /** 诊断用：返回 [-range, range] 内以 step 采样的分数曲线。 */
    public static double[] scoreCurve(GrayImage src, double rangeDeg, double stepDeg) {
        Ink ink = prepare(src, 4);
        if (ink == null) return new double[0];
        int n = (int) Math.round(2 * rangeDeg / stepDeg) + 1;
        double[] curve = new double[n];
        for (int i = 0; i < n; i++) {
            curve[i] = ink.score(-rangeDeg + i * stepDeg);
        }
        return curve;
    }

    private record Ink(int[] px, int[] py, int n, int w, int h, double ratio) {

        double score(double angleDeg) {
            return profile(angleDeg).differentialScore();
        }

        double structure(double angleDeg) {
            return profile(angleDeg).structureCv();
        }

        private Profile profile(double angleDeg) {
            double tanA = Math.tan(Math.toRadians(angleDeg));
            int shift = (int) Math.ceil(Math.abs(tanA) * w) + 2;
            int rows = h + 2 * shift;
            double[] sums = new double[rows];
            double[] offsetX = new double[w];
            for (int x = 0; x < w; x++) {
                offsetX[x] = x * tanA;
            }
            // 小数权重剪切：一个像素按比例分到相邻两行，避免取整造成的"行压缩"假峰
            for (int i = 0; i < n; i++) {
                double r = py[i] + offsetX[px[i]] + shift;
                int r0 = (int) r;
                double frac = r - r0;
                sums[r0] += 1.0 - frac;
                sums[r0 + 1] += frac;
            }
            return new Profile(sums, shift);
        }
    }

    /** 一次剪切得到的行投影，以及两种互相独立的判据。 */
    private record Profile(double[] sums, int shift) {

        /** 相邻行投影之差的平方和：对齐时最大，是找角度的目标函数。 */
        double differentialScore() {
            double total = 0;
            for (int i = 1; i < sums.length; i++) {
                double d = sums[i] - sums[i - 1];
                total += d * d;
            }
            return total;
        }

        /**
         * 行投影的变异系数平方。文字排版对齐后行间会出现成片的空行，
         * 均值不变而方差极大；纹理/照片/噪点页的行投影是平滑的，该值很小。
         * 这个特征与墨迹密度、页数、扫描分辨率都无关，适合做可靠性判据。
         */
        double structureCv() {
            int from = shift;
            int to = sums.length - shift;
            int count = to - from;
            if (count <= 8) return 0;
            double mean = 0;
            for (int i = from; i < to; i++) mean += sums[i];
            mean /= count;
            if (mean <= 1e-9) return 0;
            double var = 0;
            for (int i = from; i < to; i++) {
                double d = sums[i] - mean;
                var += d * d;
            }
            return var / count / (mean * mean);
        }
    }

    /** 降采样 + 大津二值化 + 去页边，得到待打分的墨迹点集；不可用时返回 null。 */
    private static Ink prepare(GrayImage src, int downscale) {
        GrayImage small = src.downscale(downscale);
        int w = small.width;
        int h = small.height;
        if (w < 40 || h < 40) return null;

        int threshold = small.otsuThreshold();
        int capacity = Math.max(64, w * h / 8);
        int[] px = new int[capacity];
        int[] py = new int[capacity];
        int n = 0;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if ((small.data[row + x] & 0xFF) < threshold) {
                    if (n == px.length) {
                        px = java.util.Arrays.copyOf(px, n * 2);
                        py = java.util.Arrays.copyOf(py, n * 2);
                    }
                    px[n] = x;
                    py[n] = y;
                    n++;
                }
            }
        }
        double ratio = (double) n / (w * h);
        if (ratio < MIN_INK || ratio > MAX_INK) {
            return new Ink(px, py, 0, w, h, ratio);
        }

        // 去页边：扫描仪边缘阴影是长直线，会压过正文信号
        int margin = Math.max(2, Math.min(w, h) / 40);
        int[] pxb = new int[n];
        int[] pyb = new int[n];
        int nb = 0;
        for (int i = 0; i < n; i++) {
            if (px[i] > margin && px[i] < w - margin && py[i] > margin && py[i] < h - margin) {
                pxb[nb] = px[i];
                pyb[nb] = py[i];
                nb++;
            }
        }
        if (nb < 64) return null;
        return new Ink(pxb, pyb, nb, w, h, ratio);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
