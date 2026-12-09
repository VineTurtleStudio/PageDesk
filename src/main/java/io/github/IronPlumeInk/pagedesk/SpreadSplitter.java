package io.github.IronPlumeInk.pagedesk;

/**
 * 双页摊开扫描的跨页拆分：找出两页之间的装订线。
 *
 * 判据不靠"中间一定有条白缝"——装订处的样子有三种：
 * 白缝（书被压平，缝里是白纸）、阴影缝（书页翘起，缝里是一条暗带）、
 * 以及缝里还带点邻页的字。所以同时看两个信号：
 *   1) 该列的墨迹量明显少于两侧文字列（白缝）；
 *   2) 该列的纸面亮度（列内 95 分位）明显低于两侧（阴影缝）。
 *
 * 单独看任何一个都会误判：只看墨迹，阴影缝会被当成"有内容"；只看亮度，
 * 跨页整幅插图会被当成缝。所以再加一条硬约束——候选缝左右各 6% 宽处必须是"纸"，
 * 因为缝一定夹在两块文字页边距之间，而整幅插图的中间没有纸。
 *
 * 阈值用"纸面亮度 - 70"而不是大津法：正文只占整页几个百分点，双峰不明显时
 * 大津法会把阈值压到笔画一侧，墨迹量直接算成 0，后面的判据全部失效。
 */
public final class SpreadSplitter {

    /** split=true 时，左半取 [0,leftEnd)，右半取 [rightStart,width)。 */
    public record Result(boolean split, int leftEnd, int rightStart, double score, String reason) {
    }

    /** 比这更接近正方形的页面不像双页摊开（A4 双页摊开约 1.41:1）。 */
    public static final double MIN_ASPECT = 1.15;
    /** 候选缝左右各 6% 宽的邻域必须像纸，允许比纸略暗一点。 */
    private static final int NEIGHBOR_DROP = 12;
    /** 纸面亮度差超过这个值才算"暗缝"。 */
    private static final double PAPER_DROP = 28;
    /** 墨迹比两侧少到 55% 才算"白缝"。 */
    private static final double INK_DEFICIT = 0.55;
    /** 缝两侧各自的墨迹占比下限，太低说明只是空白页边。 */
    private static final double MIN_HALF_INK = 0.02;
    /** 半页里"整行全白"的行占比下限：文字页有行距，连续调插图没有。 */
    private static final double MIN_BLANK_ROW = 0.20;
    /** 缝的宽度上限（占页宽）：超过这个比例就是"大片空白"，不是装订线。 */
    private static final double MAX_BAND_RATIO = 0.18;
    /** 缝不在正中间，允许偏到 32%~68%，但切出来的半页不能太窄。 */
    private static final double CENTER_LO = 0.32;
    private static final double CENTER_HI = 0.68;
    private static final double MIN_HALF_WIDTH = 0.25;
    /** 竖向抽样步长：每 2 行取一次，既保住细笔画的对比度，又只花一半时间。 */
    private static final int ROW_STEP = 2;

    private SpreadSplitter() {
    }

    public static Result detect(GrayImage img) {
        int w = img.width;
        int h = img.height;
        if (w < 600 || h < 300) return no("页面太小,不判断");
        if ((double) w / h < MIN_ASPECT) return no("版面不够宽");

        int top = Math.max(1, (int) (h * 0.05));
        int bot = h - top;
        int samples = Math.max(1, (bot - top) / ROW_STEP);

        int[] globalHist = new int[256];
        int globalCount = 0;
        for (int y = top; y < bot; y += 8) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                globalHist[img.data[row + x] & 0xFF]++;
                globalCount++;
            }
        }
        int paperLevel = percentile(globalHist, globalCount, 0.90);
        int threshold = Math.max(10, paperLevel - 70);

        int[] inkRaw = new int[w];
        double[] paperRaw = new double[w];
        double[] paperFrac = new double[w];
        double[] colStd = new double[w];
        int[] hist = new int[256];
        for (int x = 0; x < w; x++) {
            java.util.Arrays.fill(hist, 0);
            int count = 0;
            int paperCount = 0;
            double sum = 0;
            double sumSq = 0;
            for (int y = top; y < bot; y += ROW_STEP) {
                int v = img.data[y * w + x] & 0xFF;
                hist[v]++;
                count++;
                sum += v;
                sumSq += (double) v * v;
                if (v >= threshold) paperCount++;
                if (v < threshold) inkRaw[x]++;
            }
            paperRaw[x] = percentile(hist, count, 0.95);
            paperFrac[x] = count == 0 ? 0 : (double) paperCount / count;
            // 列内标准差：阴影缝是一条"稳定偏暗"的带，插图的暗列则会忽明忽暗
            double mean = count == 0 ? 0 : sum / count;
            double var = count == 0 ? 0 : Math.max(0, sumSq / count - mean * mean);
            colStd[x] = Math.sqrt(var);
        }
        double[] ink = smooth(inkRaw, Math.max(2, w / 120));
        double[] paper = smooth(paperRaw, Math.max(2, w / 120));

        // 两侧基线：取左右各一段文字列的平均墨迹量（列与列之间有空隙，取中位数会得 0），
        // 纸面亮度用中位数（避开个别阴影列）。
        double inkBase = Math.min(mean(ink, (int) (w * 0.03), (int) (w * 0.30)),
                mean(ink, (int) (w * 0.70), (int) (w * 0.97)));
        double paperBase = Math.min(median(paper, (int) (w * 0.03), (int) (w * 0.30)),
                median(paper, (int) (w * 0.70), (int) (w * 0.97)));

        if (Boolean.getBoolean("pagedesk.debug.split")) {
            int maxInk = 0;
            int nonzero = 0;
            for (int x = 0; x < w; x++) {
                if (inkRaw[x] > maxInk) maxInk = inkRaw[x];
                if (inkRaw[x] > 0) nonzero++;
            }
            System.out.printf(java.util.Locale.ROOT,
                    "[split] %dx%d thr=%d paperLevel=%d inkBase=%.1f paperBase=%.0f"
                            + " 最大列墨迹=%d 有墨列数=%d%n",
                    w, h, threshold, paperLevel, inkBase, paperBase, maxInk, nonzero);
        }
        if (inkBase <= 0 || paperBase < 60) return no("两侧没有足够的文字页");

        int lo = Math.max(2, (int) (w * CENTER_LO));
        int hi = Math.min(w - 3, (int) (w * CENTER_HI));
        int bestX = -1;
        double bestScore = 0;
        for (int x = lo; x <= hi; x++) {
            double deficit = 1.0 - ink[x] / inkBase;
            double paperScore = (paperBase - paper[x]) / PAPER_DROP;
            double score = Math.max(deficit, paperScore);
            if (score > bestScore) {
                bestScore = score;
                bestX = x;
            }
        }
        if (bestX < 0) return no("中间找不到缝");

        boolean inkSeam = 1.0 - ink[bestX] / inkBase >= INK_DEFICIT;
        boolean shadowSeam = (paperBase - paper[bestX]) / PAPER_DROP >= 1.0;
        // 缝必须"整条都是同一种东西"：白缝从上到下是纸，阴影缝从上到下都暗且稳定。
        // 只看某一项会栽在插图上——插图里总有几列恰好没墨、或恰好偏暗。
        boolean whiteBand = paperFrac[bestX] >= 0.85;
        boolean darkBand = paperFrac[bestX] <= 0.15 && colStd[bestX] <= 25;
        inkSeam &= whiteBand;
        shadowSeam &= darkBand;
        if (Boolean.getBoolean("pagedesk.debug.split")) {
            System.out.printf(java.util.Locale.ROOT,
                    "[split] best=%d score=%.2f inkC=%.1f paperC=%.0f paperFrac=%.2f std=%.1f"
                            + " inkSeam=%s shadowSeam=%s%n",
                    bestX, bestScore, ink[bestX], paper[bestX], paperFrac[bestX], colStd[bestX],
                    inkSeam, shadowSeam);
        }
        if (!inkSeam && !shadowSeam) return no("中间没有明显缝隙");

        // 缝必须窄。真实装订线是"左页右边距 + 缝本身 + 右页左边距"，一般不超过页宽 18%。
        // 若合格区域很宽，那说明是"文字没排到页边"留下的大片空白，不是缝——
        // 在那种空白里下刀会把一页文字切掉一半。
        int bandL = bestX;
        int bandR = bestX;
        while (bandL > 1 && seamLike(bandL - 1, ink, paper, inkBase, paperBase)) bandL--;
        while (bandR < w - 2 && seamLike(bandR + 1, ink, paper, inkBase, paperBase)) bandR++;
        double bandRatio = (bandR - bandL + 1) / (double) w;
        if (Boolean.getBoolean("pagedesk.debug.split")) {
            System.out.printf(java.util.Locale.ROOT, "[split] 缝宽 %d~%d 占 %.0f%%%n",
                    bandL, bandR, bandRatio * 100);
        }
        if (bandRatio > MAX_BAND_RATIO) {
            return no(String.format(java.util.Locale.ROOT, "缝太宽(占 %.0f%%)", bandRatio * 100));
        }
        int cut = (bandL + bandR) / 2;

        // 缝两侧必须是纸：这一条挡住"跨页整幅插图"被当成缝
        int gap = Math.max(2, (int) (w * 0.06));
        int leftNb = Math.max(0, bestX - gap);
        int rightNb = Math.min(w - 1, bestX + gap);
        if (paper[leftNb] < paperBase - NEIGHBOR_DROP || paper[rightNb] < paperBase - NEIGHBOR_DROP) {
            return no("缝隙两侧不是纸,可能是跨页插图");
        }

        int leftW = cut;
        int rightW = w - cut;
        if (leftW < w * MIN_HALF_WIDTH || rightW < w * MIN_HALF_WIDTH) return no("切开后有一半过窄");
        if (halfInk(inkRaw, 0, cut, samples) < MIN_HALF_INK
                || halfInk(inkRaw, cut + 1, w, samples) < MIN_HALF_INK) {
            return no("有一半几乎没有内容");
        }
        // 两半必须是"有行距的文字块"：文字页在行与行之间总有整行全白，
        // 而连续调插图几乎没有全白行。这一条把"跨页整幅插图"彻底挡在外面。
        // 统计时避开缝本身（阴影缝是一条横跨全高的暗带，会把"全白行"吃成 0）。
        double blankL = blankRowFrac(img, 0, cut - gap, threshold, top, bot);
        double blankR = blankRowFrac(img, cut + gap, w, threshold, top, bot);
        if (Boolean.getBoolean("pagedesk.debug.split")) {
            System.out.printf(java.util.Locale.ROOT, "[split] 全白行比例 左=%.2f 右=%.2f%n",
                    blankL, blankR);
        }
        if (blankL < MIN_BLANK_ROW || blankR < MIN_BLANK_ROW) {
            return no("两半都不像文字页,可能是整幅插图");
        }

        // 阴影缝是一条横跨全高的暗带，留在半页边缘会被 OCR 读成噪点内容，
        // 所以把"确认是暗带"的那一段列整段削掉：左半到暗带起点为止，右半从暗带终点开始。
        int leftEnd = cut;
        int rightStart = cut;
        if (shadowSeam) {
            int darkFrom = -1;
            int darkTo = -1;
            for (int x = bandL; x <= bandR; x++) {
                if (paper[x] < paperBase - 15) {
                    if (darkFrom < 0) darkFrom = x;
                    darkTo = x;
                }
            }
            if (darkFrom >= 0) {
                leftEnd = darkFrom;
                rightStart = darkTo + 1;
            }
        }

        return new Result(true, leftEnd, rightStart, bestScore, null);
    }

    /** 该列是否属于"缝"（暗到或空到一定程度）。 */
    private static boolean seamLike(int x, double[] ink, double[] paper,
                                    double inkBase, double paperBase) {
        return 1.0 - ink[x] / inkBase >= INK_DEFICIT
                || (paperBase - paper[x]) / PAPER_DROP >= 0.7;
    }

    /** 半页里"整行一个墨点都没有"的行占比。 */
    private static double blankRowFrac(GrayImage img, int x0, int x1, int threshold,
                                       int top, int bot) {
        int rows = 0;
        int blank = 0;
        for (int y = top; y < bot; y += ROW_STEP) {
            int row = y * img.width;
            boolean anyInk = false;
            for (int x = Math.max(0, x0); x < Math.min(x1, img.width); x++) {
                if ((img.data[row + x] & 0xFF) < threshold) {
                    anyInk = true;
                    break;
                }
            }
            rows++;
            if (!anyInk) blank++;
        }
        return rows == 0 ? 0 : (double) blank / rows;
    }

    private static Result no(String reason) {
        return new Result(false, -1, -1, 0, reason);
    }

    /** 用同一张图上的列墨迹计数算半页墨迹占比，避免再算一遍全页阈值。 */
    private static double halfInk(int[] inkPerColumn, int from, int to, int samples) {
        long sum = 0;
        for (int x = Math.max(0, from); x < Math.min(inkPerColumn.length, to); x++) {
            sum += inkPerColumn[x];
        }
        long area = (long) Math.max(1, to - from) * Math.max(1, samples);
        return (double) sum / area;
    }

    private static double[] smooth(int[] src, int radius) {
        double[] out = new double[src.length];
        for (int i = 0; i < src.length; i++) {
            int from = Math.max(0, i - radius);
            int to = Math.min(src.length - 1, i + radius);
            double sum = 0;
            for (int j = from; j <= to; j++) sum += src[j];
            out[i] = sum / (to - from + 1);
        }
        return out;
    }

    private static double[] smooth(double[] src, int radius) {
        double[] out = new double[src.length];
        for (int i = 0; i < src.length; i++) {
            int from = Math.max(0, i - radius);
            int to = Math.min(src.length - 1, i + radius);
            double sum = 0;
            for (int j = from; j <= to; j++) sum += src[j];
            out[i] = sum / (to - from + 1);
        }
        return out;
    }

    private static double mean(double[] v, int from, int to) {
        int lo = Math.max(0, Math.min(from, v.length));
        int hi = Math.max(lo, Math.min(to, v.length));
        if (hi <= lo) return 0;
        double sum = 0;
        for (int i = lo; i < hi; i++) sum += v[i];
        return sum / (hi - lo);
    }

    private static double median(double[] v, int from, int to) {        int n = Math.max(0, Math.min(to, v.length) - Math.max(0, from));
        if (n <= 0) return 0;
        double[] copy = new double[n];
        System.arraycopy(v, Math.max(0, from), copy, 0, n);
        java.util.Arrays.sort(copy);
        return copy[n / 2];
    }

    private static int percentile(int[] hist, int total, double q) {
        if (total <= 0) return 255;
        long target = (long) (total * q);
        long acc = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= target) return v;
        }
        return 255;
    }
}
