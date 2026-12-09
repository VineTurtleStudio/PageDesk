package io.github.IronPlumeInk.pagedesk;

/**
 * 页级质量提示：只用拉普拉斯方差判"这页糊了没有"。
 *
 * 道理很简单：清晰文字页里纸面几乎是常数、笔画处是硬边，二阶差分只在笔画上有值，
 * 方差很大；失焦页到处是缓变灰阶，二阶差分很小，方差随之塌下去。
 * 它不判断"字好不好认"，只提示"这页可能拍糊了，值得重扫"。
 */
public final class QualityCheck {

    /** 低于此值提示可能失焦。在 300dpi A4 文字页上清晰样张约 100+，σ=3 的模糊样张约 3~6。 */
    public static final double BLUR_THRESHOLD = 20.0;

    private QualityCheck() {
    }

    public static double laplacianVariance(GrayImage img) {
        if (img.width < 3 || img.height < 3) return Double.NaN;
        double sum = 0;
        double sumSq = 0;
        long n = 0;
        int w = img.width;
        for (int y = 1; y < img.height - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int c = img.data[row + x] & 0xFF;
                int lap = 4 * c
                        - (img.data[row - w + x] & 0xFF)
                        - (img.data[row + w + x] & 0xFF)
                        - (img.data[row + x - 1] & 0xFF)
                        - (img.data[row + x + 1] & 0xFF);
                sum += lap;
                sumSq += (double) lap * lap;
                n++;
            }
        }
        if (n == 0) return Double.NaN;
        double mean = sum / n;
        return sumSq / n - mean * mean;
    }
}
