package io.github.IronPlumeInk.pagedesk;

/**
 * 页面统计：墨迹占比 + 照片块占比。
 *
 * 照片判定的基准是「每一列的纸面亮度」（列内 95 分位），而不是全页统一阈值——
 * 扫描仪的照明沿扫描方向变化，只有按列取基准，才能同时容忍左暗右亮和装订阴影。
 * 一张文字页的每一列都有大片纸面（列 95 分位≈纸面）；插图所在的列没有，95 分位明显偏低。
 */
public final class PageStats {

    public record Stats(double inkRatio, double photoRatio, int backgroundLevel) {
        public String suggestion() {
            if (photoRatio > 0.30) return "photo";
            if (inkRatio < 0.004) return "blank";
            return "text";
        }
    }

    private static final int BLOCK = 32;
    private static final int PHOTO_DROP = 25;

    private PageStats() {
    }

    public static Stats analyze(GrayImage img) {
        int w = img.width;
        int h = img.height;

        int[] hist = new int[256];
        for (byte b : img.data) hist[b & 0xFF]++;
        int paper = percentile(hist, img.data.length, 0.90);
        int inkThreshold = Math.max(10, paper - 70);

        long ink = 0;
        for (byte b : img.data) {
            if ((b & 0xFF) < inkThreshold) ink++;
        }

        // 每列的纸面亮度
        int[] columnPaper = new int[w];
        int[] colHist = new int[256];
        for (int x = 0; x < w; x++) {
            java.util.Arrays.fill(colHist, 0);
            int count = 0;
            for (int y = 0; y < h; y += 2) {
                colHist[img.data[y * w + x] & 0xFF]++;
                count++;
            }
            columnPaper[x] = percentile(colHist, count, 0.95);
        }

        int photoBlocks = 0;
        int totalBlocks = 0;
        int[] tileHist = new int[256];
        for (int by = 0; by + BLOCK <= h; by += BLOCK) {
            for (int bx = 0; bx + BLOCK <= w; bx += BLOCK) {
                java.util.Arrays.fill(tileHist, 0);
                int tilePaper = 0;
                int max = 0;
                int min = 255;
                for (int y = by; y < by + BLOCK; y++) {
                    int row = y * w;
                    for (int x = bx; x < bx + BLOCK; x++) {
                        int v = img.data[row + x] & 0xFF;
                        tileHist[v]++;
                        if (v > max) max = v;
                        if (v < min) min = v;
                    }
                }
                for (int x = bx; x < bx + BLOCK; x++) {
                    if (columnPaper[x] > tilePaper) tilePaper = columnPaper[x];
                }
                int p95 = percentile(tileHist, BLOCK * BLOCK, 0.95);
                // 95 分位明显低于该列纸面亮度 -> 这块没有"纸"，是连续中间调内容
                boolean photo = tilePaper >= 80
                        && p95 < tilePaper - PHOTO_DROP
                        && (max - min) > 30;
                if (photo) photoBlocks++;
                totalBlocks++;
            }
        }

        long px = (long) w * h;
        double inkRatio = (double) ink / px;
        double photoRatio = totalBlocks == 0 ? 0 : (double) photoBlocks / totalBlocks;
        return new Stats(inkRatio, photoRatio, paper);
    }

    private static int percentile(int[] hist, long total, double q) {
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
