package io.github.IronPlumeInk.pagedesk;

/**
 * 页边裁切：在 1/4 分辨率上用行/列墨迹投影找内容包围盒，去掉扫描白边和装订阴影。
 *
 * 判据全部相对本页背景，不用绝对亮度——灰纸扫描时纸面可能只有 190，绝对阈值会失效。
 * 判定失败（内容过少、包围盒过小）时返回 null，让调用方保留原图。
 */
public final class BorderCropper {

    public record Box(int x, int y, int w, int h) {
    }

    /** 行/列上超过该比例的宽度被认为有内容。 */
    private static final double RELATIVE_INK_THRESHOLD = 0.005;
    private static final double MIN_AREA_RATIO = 0.15;

    private BorderCropper() {
    }

    public static Box contentBox(GrayImage img, double padRatio) {
        GrayImage small = img.downscale(4);
        int w = small.width;
        int h = small.height;
        if (w < 32 || h < 32) return null;

        int threshold = small.otsuThreshold();
        // 忽略最外圈：扫描仪玻璃边阴影通常是长直线
        int edge = Math.max(1, Math.min(w, h) / 60);
        int innerW = w - 2 * edge;
        if (innerW < 10) return null;
        int minRowInk = Math.max(2, (int) (innerW * RELATIVE_INK_THRESHOLD));
        int minColInk = Math.max(2, (int) (h * RELATIVE_INK_THRESHOLD));

        int[] rowInk = new int[h];
        int[] colInk = new int[w];
        for (int y = edge; y < h - edge; y++) {
            int row = y * w;
            int count = 0;
            for (int x = edge; x < w - edge; x++) {
                if ((small.data[row + x] & 0xFF) < threshold) {
                    count++;
                    colInk[x]++;
                }
            }
            rowInk[y] = count;
        }

        int top = -1, bottom = -1, left = -1, right = -1;
        for (int y = edge; y < h - edge; y++) {
            if (rowInk[y] >= minRowInk) {
                if (top < 0) top = y;
                bottom = y;
            }
        }
        for (int x = edge; x < w - edge; x++) {
            if (colInk[x] >= minColInk) {
                if (left < 0) left = x;
                right = x;
            }
        }
        if (top < 0 || left < 0) return null;

        // 小图坐标 -> 原图坐标
        double fx = (double) img.width / w;
        double fy = (double) img.height / h;
        int pad = (int) Math.round(Math.min(img.width, img.height) * padRatio);
        int x0 = Math.max(0, (int) Math.floor(left * fx) - pad);
        int y0 = Math.max(0, (int) Math.floor(top * fy) - pad);
        int x1 = Math.min(img.width - 1, (int) Math.ceil((right + 1) * fx) + pad);
        int y1 = Math.min(img.height - 1, (int) Math.ceil((bottom + 1) * fy) + pad);
        Box box = new Box(x0, y0, x1 - x0 + 1, y1 - y0 + 1);

        double ratio = (double) box.w() * box.h() / ((double) img.width * img.height);
        if (ratio < MIN_AREA_RATIO) return null;
        if (box.w() < 32 || box.h() < 32) return null;
        return box;
    }

    public static GrayImage crop(GrayImage img, Box box) {
        GrayImage out = new GrayImage(box.w(), box.h());
        for (int y = 0; y < box.h(); y++) {
            System.arraycopy(img.data, (box.y() + y) * img.width + box.x(),
                    out.data, y * box.w(), box.w());
        }
        return out;
    }
}
