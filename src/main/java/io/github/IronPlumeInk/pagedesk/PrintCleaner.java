package io.github.IronPlumeInk.pagedesk;

import java.util.BitSet;

/**
 * 印刷品还原（{@code --profile print}）：让处理过的页面看起来像原生电子文档，而不是扫描件。
 *
 * 与 {@link BackgroundFlattener} 的区别只有一个字——彻底：
 * 压平只是把纸底抬到接近白（留 1.6 倍增益上限，怕把淡墨一起抬没），
 * 还原是把这一带的纸直接当 255，再把中间调按一条硬曲线拉开，于是
 * <ul>
 *   <li>纸面纹理、扫描噪点、装订阴影、背面透印全部落在白点上，变成纯白；</li>
 *   <li>笔画落到黑点上，边缘仍是连续灰阶（不做二值化，300dpi 下不会出现台阶）；</li>
 *   <li>孤立黑点（灰尘、墨渣）按连通块剔掉；</li>
 *   <li>照片/插图沿用 {@link PaperWhitener} 的掩膜保护，不参与这条曲线。</li>
 * </ul>
 *
 * 归一化用局部纸底而不是全页常数：左暗右亮的照明梯度下，全页常数会把左边压成黑、
 * 右边刷成白。
 */
public final class PrintCleaner {

    private PrintCleaner() {
    }

    /** 归一化后 ≥ 此值就当纸（纯白）。纸面不匀、噪点、透印都在这条线以上。 */
    static final int DEFAULT_WHITE = 210;
    /** 归一化后 ≤ 此值就当墨（纯黑）。 */
    static final int DEFAULT_BLACK = 85;
    /** 孤立黑点的面积上限（像素）与包围盒边长上限，超过就当笔画保留。 */
    private static final int SPECK_AREA = 6;
    private static final int SPECK_SIZE = 3;
    /** 纸底估计的局部半径：粗网格宽度的 1/24（300dpi A4 约 100px），够跨过照明梯度。 */
    private static final int FIELD_DIVISOR = 24;

    /**
     * 还原结果：是否做了，被当成图块保护下来的页面占比，被当作装订阴影抬回来的面积占比，
     * 以及去掉的扫描仪黑边面积占比。
     * 保护占比高说明这页有大块暗区（整版插图），那一条不会被刷白；
     * 阴影占比高说明有大片纸被整体压暗，已经抬回纯白——两件事要在控制台分开讲。
     */
    public record Report(boolean cleaned, double protectedRatio, double shadowRatio,
                         double borderRatio) {
    }

    /**
     * @return 是否真的还原了（整页偏暗、或整页以图为主时返回 false，由调用方按"跳过"处理）
     */
    public static boolean clean(GrayImage img) {
        return clean(img, DEFAULT_WHITE, DEFAULT_BLACK);
    }

    public static boolean clean(GrayImage img, int white, int black) {
        return restore(img, white, black).cleaned();
    }

    /**
     * @param white 归一化亮度 ≥ 此值判纸（0~255）。调高会把浅灰也留在图上（淡笔画保住，纸不那么纯白）；
     *              调低纸更干净，但很淡的墨会一起消失。
     * @param black 归一化亮度 ≤ 此值判墨（0~255）。
     */
    public static Report restore(GrayImage img, int white, int black) {
        Report skipped = new Report(false, 0, 0, 0);
        if (white < 20 || white > 255 || black < 0 || black > white - 20) return skipped;
        int w = img.width;
        int h = img.height;
        if (w < 64 || h < 64) return skipped;

        // 纸底和纸底场都必须在动像素之前算：黑边、装订阴影刷白之后，
        // 那一片 255 会把旁边正常纸的纸底一起带高，边缘留一圈灰（实测约 190px 宽的淡灰框）。
        GrayImage coarse = img.downscale(8);
        GrayImage field = BackgroundFlattener.paperField(coarse, FIELD_DIVISOR);

        // 扫描仪黑边先去掉：它又暗又平，会被图块掩膜当"深色插图"整块保护下来，
        // 后面所有步骤都清不掉。填成纯白之后再去算掩膜。
        int[] border = EdgeBorder.detect(img);
        EdgeBorder.clear(img, border);
        double borderRatio = EdgeBorder.ratio(img, border);

        int paperLvl = PaperWhitener.paperLevel(img);
        if (paperLvl < 110) return skipped;  // 整页不是"纸 + 墨"

        if (w / 8 < 8 || h / 8 < 8) return skipped;

        // 整页以图为主（漫画/画册/整版插图）不还原：曲线会把照片压成硬调
        PaperWhitener.Mask probe = PaperWhitener.analyze(img, Pipeline.MAX_PHOTO_RATIO_FOR_MIXED);
        if (probe == null) return skipped;

        // 装订阴影/拍摄暗带：先只找出来，不动像素。归一化的纸底必须用没动过的图算，
        // 否则刷白的那一条会把旁边正常纸的纸底一起带高、边缘留一圈灰。
        ShadowLifter.Band[] bands = ShadowLifter.detect(img);
        PaperWhitener.Mask mask = ShadowLifter.stripBands(img, probe, bands);
        double shadow = 0;
        for (ShadowLifter.Band b : bands) {
            shadow += (double) (b.x1() - b.x0()) * (b.y1() - b.y0()) / ((double) w * h);
        }
        PaperWhitener.RectAlpha alpha = new PaperWhitener.RectAlpha(mask);
        if (Boolean.getBoolean("pagedesk.debug.clean")) {
            System.out.printf("[print] 纸底=%d 白点=%d 黑点=%d 保护矩形=%d 阴影带=%d/%.1f%% 黑边=%d/%d/%d/%d%n",
                    paperLvl, white, black, mask.rectCount, bands.length, shadow * 100,
                    border[0], border[1], border[2], border[3]);
        }

        // 暗带里的纸直接判白：用**原图**的当地纸色判，判据是"≥0.8×当地纸色"，
        // 笔画远在这条线以下，不动。
        ShadowLifter.whiten(img, bands);

        BackgroundFlattener.normalize(img, field, (x, y, v, paper) -> {
            int den = Math.max(paper, 96);
            int n = (int) Math.min(255L, (255L * v) / den);
            int out;
            if (n >= white) out = 255;
            else if (n <= black) out = 0;
            else out = (n - black) * 255 / (white - black);
            float a = alpha.at(x, y);
            if (a <= 0f) return out;
            if (a >= 1f) return v;          // 照片内部一个像素都不动
            return (int) Math.round(v * a + out * (1 - a));
        });

        removeSpecks(img, mask);
        return new Report(true, (double) mask.covered / (mask.cols * mask.rows), shadow, borderRatio);
    }

    /**
     * 剔掉孤立黑点：灰尘、墨渣、纸屑在归一化后会被放大成明显的黑点。
     * 判据是 8 连通块很小（≤6 像素）且外接盒 ≤3×3——标点（句号、顿号）比这个大，
     * 而笔画的任何一段都和主体相连，不会被当成孤立点。
     */
    private static void removeSpecks(GrayImage img, PaperWhitener.Mask mask) {
        int w = img.width;
        int h = img.height;
        int cols = mask.cols;
        int tile = PaperWhitener.TILE;
        BitSet dark = new BitSet(w * h);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int tileRow = (y / tile) * cols;
            for (int x = 0; x < w; x++) {
                if ((img.data[row + x] & 0xFF) >= 220) continue;
                if (mask.photo[tileRow + x / tile]) continue;
                dark.set(row + x);
            }
        }
        if (dark.isEmpty()) return;

        BitSet seen = new BitSet(w * h);
        int[] stack = new int[256];
        int[] members = new int[256];
        for (int start = dark.nextSetBit(0); start >= 0; start = dark.nextSetBit(start + 1)) {
            if (seen.get(start)) continue;
            int top = 0;
            int count = 0;
            int minX = Integer.MAX_VALUE;
            int maxX = -1;
            int minY = Integer.MAX_VALUE;
            int maxY = -1;
            stack[top++] = start;
            seen.set(start);
            while (top > 0) {
                int p = stack[--top];
                if (count == members.length) members = java.util.Arrays.copyOf(members, count * 2);
                members[count++] = p;
                int x = p % w;
                int y = p / w;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= h) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int xx = x + dx;
                        if (xx < 0 || xx >= w) continue;
                        int q = yy * w + xx;
                        if (!dark.get(q) || seen.get(q)) continue;
                        if (top == stack.length) stack = java.util.Arrays.copyOf(stack, top * 2);
                        stack[top++] = q;
                        seen.set(q);
                    }
                }
            }
            if (count > SPECK_AREA) continue;
            if (maxX - minX + 1 > SPECK_SIZE || maxY - minY + 1 > SPECK_SIZE) continue;
            for (int i = 0; i < count; i++) img.data[members[i]] = (byte) 255;
        }
    }
}