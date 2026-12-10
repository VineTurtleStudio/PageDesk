package io.github.IronPlumeInk.pagedesk;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * 自检：造已知倾斜的合成扫描页，验证纠斜精度与整条管线。
 * 不依赖 JUnit，直接运行：java -cp "target/classes;target/test-classes" ...SelfCheck
 */
public final class SelfCheck {

    private static final int W = 2480;  // A4 @ 300 dpi
    private static final int H = 3508;

    public static void main(String[] args) throws Exception {
        Path dir = Path.of("build/selfcheck");
        Files.createDirectories(dir);

        GrayImage clean = syntheticPage(6, 34, true);
        ImageIO.write(syntheticPage(6, 34, false).toBufferedImage(), "png", dir.resolve("4_textonly.png").toFile());
        ImageIO.write(clean.toBufferedImage(), "png", dir.resolve("1_page.png").toFile());

        GrayImage skewed = Rotator.rotate(clean, 3.7);
        ImageIO.write(skewed.toBufferedImage(), "png", dir.resolve("2_skewed.png").toFile());

        SkewEstimator.Result est = SkewEstimator.estimate(skewed, 10);
        GrayImage corrected = Rotator.rotate(skewed, est.angleDeg());
        SkewEstimator.Result residual = SkewEstimator.estimate(corrected, 5);

        Pipeline.Options options = new Pipeline.Options(true, 10, true, true, true, 0.5, "auto", false, false);
        Pipeline.Outcome outcome = Pipeline.process(skewed, options);
        ImageIO.write(outcome.image().toBufferedImage(), "png", dir.resolve("3_after.png").toFile());

        System.out.printf("样张尺寸        : %dx%d (A4 @300dpi)%n", W, H);
        System.out.printf("真值倾斜        : %+.2f° (顺时针)%n", 3.7);
        System.out.printf("估计校正角      : %+.2f°  误差 %.2f°  置信 %.1f  峰强 %.2e  墨迹 %.1f%%%n",
                est.angleDeg(), Math.abs(est.angleDeg() + 3.7), est.confidence(),
                est.peakStrength(), est.inkRatio() * 100);
        System.out.printf("校正后残余倾斜  : %+.2f°%n", residual.angleDeg());
        System.out.printf("成品            : %dx%d  预设=%s  压平=%s  裁切=%s%n",
                outcome.image().width, outcome.image().height, outcome.presetUsed(),
                outcome.cleaned(), outcome.box() != null);
        System.out.println();

        boolean ok = true;
        ok &= Math.abs(est.angleDeg() + 3.7) <= 0.30;
        ok &= Math.abs(residual.angleDeg()) <= 0.20;
        ok &= printCase("常规文字页", clean, 3.7, 0.30);
        ok &= printCase("强噪点文字页", syntheticPage(26, 34, true), -2.0, 0.30);
        ok &= printCase("稀疏文字页", syntheticPage(6, 7, true), 1.2, 0.35);
        ok &= printCase("纯照片页(应放弃)", syntheticPhotoPage(), 4.0, Double.NaN);
        ok &= checkRoundTrip(false);
        ok &= checkRoundTrip(true);
        ok &= checkContentBox();
        ok &= checkExif();
        ok &= checkSplit();
        ok &= checkBlur();
        ok &= checkPdf();
        ok &= checkSplitTransform();
        ok &= checkSources();
        ok &= checkTextLayer();
        ok &= checkLayout();
        ok &= checkPerspective();
        ok &= checkMixedClean();
        ok &= checkPrintRestore();
        ok &= checkPrintShadow();
        ok &= checkStripBands();
        ok &= checkPrintBorder();
        ok &= checkPathRepair();

        System.out.println(ok ? "SELF-CHECK PASS" : "SELF-CHECK FAIL");
        if (!ok) System.exit(1);
    }

    /** 跑一个已知倾斜的样张；expectNull 表示期望"判定为不可靠、不旋转"。 */
    private static boolean printCase(String tag, GrayImage page, double skew, double tolerance) {
        GrayImage rotated = Rotator.rotate(page, skew);
        SkewEstimator.Result r = SkewEstimator.estimate(rotated, 10);
        boolean expectSkip = Double.isNaN(tolerance);
        if (expectSkip) {
            boolean pass = !r.reliable();
            System.out.printf("%-12s : 可靠=%s 角度=%+.2f° 峰/点=%.2f 峰强=%.2e 结构=%.2f -> %s%n",
                    tag, r.reliable(), r.angleDeg(), r.peakPerInk(), r.peakStrength(), r.structure(),
                    pass ? "PASS" : "FAIL");
            return pass;
        }
        double err = Math.abs(r.angleDeg() + skew);
        boolean pass = r.reliable() && err <= tolerance;
        System.out.printf("%-12s : 真值 %+.2f° 估计 %+.2f° 误差 %.2f° 峰/点=%.2f 峰强=%.2e 结构=%.2f -> %s%n",
                tag, skew, r.angleDeg(), err, r.peakPerInk(), r.peakStrength(), r.structure(),
                pass ? "PASS" : "FAIL");
        return pass;
    }

    /**
     * 坐标往返：在页上放一个纯黑方块，位置已知；倾斜后过管线，在输出图里找到这个方块，
     * 再用 PageTransform 映射回原页，中心点应该回到原位（误差几个像素内）。
     * 这是对 transform.jsonl 那套数学的硬校验——它错了，OCR 的框就全偏。
     */
    private static boolean checkRoundTrip(boolean crop) {
        GrayImage base = syntheticPage(6, 34, false);
        int sx = 1900, sy = 3200, sw = 210, sh = 150;
        for (int y = sy; y < sy + sh; y++) {
            for (int x = sx; x < sx + sw; x++) {
                base.data[y * W + x] = (byte) 20;
            }
        }
        GrayImage skewed = Rotator.rotate(base, 3.0);
        int[] truth = darkBlob(skewed, 70, 100);
        if (truth == null) {
            System.out.printf("%-12s : 倾斜页里找不到黑块 -> FAIL%n", crop ? "坐标往返(裁边)" : "坐标往返(原尺寸)");
            return false;
        }
        Pipeline.Options o = new Pipeline.Options(true, 10, crop, false, false, 0, "auto", false, false);
        Pipeline.Outcome out = Pipeline.process(skewed, o);
        int[] blob = darkBlob(out.image(), 70, 100);
        if (blob == null) {
            System.out.printf("%-12s : 输出图里找不到黑块 -> FAIL%n", crop ? "坐标往返(裁边)" : "坐标往返(原尺寸)");
            return false;
        }
        BorderCropper.Box box = out.box();
        PageTransform xf = new PageTransform(
                skewed.width, skewed.height, 0, skewed.width, skewed.height,
                out.rotated() ? out.angle() : 0, out.deskWidth(), out.deskHeight(),
                out.image().width, out.image().height,
                out.cropped() && box != null ? box.x() : PageTransform.NO_CROP,
                out.cropped() && box != null ? box.y() : PageTransform.NO_CROP, 0);
        double[] c = xf.mapPoint(blob[0] + blob[2] / 2.0, blob[1] + blob[3] / 2.0);
        double tx = truth[0] + truth[2] / 2.0;
        double ty = truth[1] + truth[3] / 2.0;
        double dx = c[0] - tx;
        double dy = c[1] - ty;
        double dist = Math.hypot(dx, dy);
        boolean pass = dist <= 3.0;
        System.out.printf("%-12s : 黑块中心 (%d,%d) -> 映射 (%.1f,%.1f) 真值 (%d,%d) 偏差 %.2fpx  锁定=%s -> %s%n",
                crop ? "坐标往返(裁边)" : "坐标往返(原尺寸)",
                blob[0] + blob[2] / 2, blob[1] + blob[3] / 2, c[0], c[1],
                (int) tx, (int) ty, dist, out.rotated() ? "是" : "否",
                pass ? "PASS" : "FAIL");
        return pass;
    }

    /** 版心应当框住内容，又不该等于整页（否则等于没检测）。 */
    private static boolean checkContentBox() {
        GrayImage page = syntheticPage(6, 34, false);
        Pipeline.Options o = new Pipeline.Options(false, 10, false, false, false, 0, "auto", false, false);
        Pipeline.Outcome out = Pipeline.process(page, o);
        BorderCropper.Box box = out.box();
        boolean pass = box != null
                && box.x() >= 0 && box.y() >= 0
                && box.x() + box.w() <= page.width && box.y() + box.h() <= page.height
                && box.w() > page.width * 0.30 && box.w() < page.width
                && box.h() > page.height * 0.30 && box.h() < page.height;
        System.out.printf("%-12s : 版心 %s / 全页 %dx%d -> %s%n", "版心检测",
                box == null ? "null" : String.format("%d,%d,%dx%d", box.x(), box.y(), box.w(), box.h()),
                page.width, page.height, pass ? "PASS" : "FAIL");
        return pass;
    }

    /** 找输出图里最大的连通"长黑条"块，返回轴对齐包围盒 {x,y,w,h}；找不到返回 null。 */
    private static int[] darkBlob(GrayImage img, int threshold, int minRun) {
        int top = -1;
        int bottom = -1;
        int left = Integer.MAX_VALUE;
        int right = -1;
        for (int y = 0; y < img.height; y++) {
            int row = y * img.width;
            int runStart = -1;
            int bestLen = 0;
            int bestStart = -1;
            for (int x = 0; x <= img.width; x++) {
                boolean dark = x < img.width && (img.data[row + x] & 0xFF) < threshold;
                if (dark && runStart < 0) {
                    runStart = x;
                } else if (!dark && runStart >= 0) {
                    if (x - runStart > bestLen) {
                        bestLen = x - runStart;
                        bestStart = runStart;
                    }
                    runStart = -1;
                }
            }
            if (bestLen >= minRun) {
                if (top < 0) top = y;
                bottom = y;
                if (bestStart < left) left = bestStart;
                if (bestStart + bestLen > right) right = bestStart + bestLen;
            }
        }
        if (top < 0 || right < 0) return null;
        return new int[]{left, top, right - left, bottom - top + 1};
    }

    /**
     * 跨页拆分：四种版面。
     * 白缝双页、阴影缝双页要切开；单栏横排、跨页整幅插图不能切。
     * 后两种是误判的主要来源，必须挡住——错切比不切更毁版面。
     */
    private static boolean checkSplit() throws Exception {
        boolean pass = true;
        String[][] cases = {
                {"白缝双页", "two-white"}, {"阴影缝双页", "two-shadow"},
                {"单栏横排", "single"}, {"跨页插图", "photo"}};
        boolean[] expectSplit = {true, true, false, false};
        for (int i = 0; i < cases.length; i++) {
            GrayImage page = spreadPage(cases[i][1]);
            SpreadSplitter.Result r = SpreadSplitter.detect(page);
            boolean okOne = r.split() == expectSplit[i];
            if (okOne && r.split()) {
                // 切线必须落在两页之间的缝里，偏出去就是切到字上了
                okOne = r.leftEnd() > page.width * 0.40 && r.leftEnd() < page.width * 0.60
                        && r.rightStart() > page.width * 0.40 && r.rightStart() < page.width * 0.60;
            }
            System.out.printf("%-12s : 版面 %s 切=%s 左止=%d 右起=%d 分=%.2f %s -> %s%n",
                    "双页拆分", cases[i][0], r.split(), r.leftEnd(), r.rightStart(), r.score(),
                    r.reason() == null ? "" : "(" + r.reason() + ")",
                    okOne ? "PASS" : "FAIL");
            pass &= okOne;
        }
        return pass;
    }

    /** 造一张横向版面：双页（白缝/阴影缝）、单栏、整幅插图。 */
    private static GrayImage spreadPage(String kind) {
        int w = 3508; // A4 对折摊开 @300dpi
        int h = 2480;
        GrayImage g = new GrayImage(w, h);
        Random rnd = new Random(11);
        for (int i = 0; i < g.data.length; i++) {
            g.data[i] = (byte) (235 + rnd.nextInt(6) - 3);
        }
        if (kind.equals("photo")) {
            // 跨页整幅插图：中间没有"纸"，列 95 分位处处偏低。
            // 用二维起伏（而不是只有 x 方向的条纹），这样每一列都是有明有暗的真实图案。
            for (int y = 100; y < h - 100; y++) {
                int row = y * w;
                for (int x = 100; x < w - 100; x++) {
                    double v = 135
                            + 30 * Math.sin(x / 55.0) * Math.sin(y / 75.0)
                            + 22 * Math.cos((x + y) / 80.0)
                            + rnd.nextInt(18);
                    g.data[row + x] = (byte) GrayImage.clamp((int) v);
                }
            }
            return g;
        }
        int leftFrom = 140;
        int leftTo = 1650;
        int rightFrom = 1860;
        int rightTo = 3370;
        if (kind.equals("single")) {
            textBlock(g, 140, 3370, 160, h - 160);
            return g;
        }
        textBlock(g, leftFrom, leftTo, 160, h - 160);
        textBlock(g, rightFrom, rightTo, 160, h - 160);
        if (kind.equals("two-shadow")) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = leftTo; x < rightFrom; x++) {
                    double d = Math.abs(x - (leftTo + rightFrom) / 2.0) / ((rightFrom - leftTo) / 2.0);
                    int v = (int) (105 + 55 * d);
                    g.data[row + x] = (byte) GrayImage.clamp(v + rnd.nextInt(6));
                }
            }
        }
        return g;
    }

    /** 画一块"文字"：逐行短横线段，行距与字宽像正文。 */
    private static void textBlock(GrayImage g, int x0, int x1, int y0, int y1) {
        Random rnd = new Random(x0 * 31L + y0);
        int lineHeight = 46;
        int gap = 18;
        int y = y0 + 20;
        while (y < y1 - 20) {
            int x = x0 + 18;
            while (x < x1 - 18) {
                int wordLen = 40 + rnd.nextInt(90);
                int end = Math.min(x1 - 18, x + wordLen);
                int thick = 9 + rnd.nextInt(3);
                for (int yy = 0; yy < thick; yy++) {
                    int row = (y + yy) * g.width;
                    for (int xx = x; xx < end; xx++) g.data[row + xx] = (byte) 30;
                }
                x = end + 14 + rnd.nextInt(10);
            }
            y += lineHeight + gap;
        }
    }

    /** 清晰页与失焦页的拉普拉斯方差必须分得开。 */
    private static boolean checkBlur() {
        GrayImage crisp = syntheticPage(6, 34, false);
        GrayImage blurred = boxBlur(boxBlur(crisp, 3), 3);
        double vCrisp = QualityCheck.laplacianVariance(crisp);
        double vBlur = QualityCheck.laplacianVariance(blurred);
        boolean pass = vCrisp > QualityCheck.BLUR_THRESHOLD
                && vBlur < QualityCheck.BLUR_THRESHOLD
                && vCrisp > vBlur * 3;
        System.out.printf("%-12s : 清晰 %.1f  失焦 %.1f  阈值 %.0f -> %s%n",
                "清晰度", vCrisp, vBlur, QualityCheck.BLUR_THRESHOLD, pass ? "PASS" : "FAIL");
        return pass;
    }

    private static GrayImage boxBlur(GrayImage src, int radius) {
        GrayImage out = new GrayImage(src.width, src.height);
        int w = src.width;
        for (int y = 0; y < src.height; y++) {
            for (int x = 0; x < w; x++) {
                int sum = 0;
                int n = 0;
                for (int dy = -radius; dy <= radius; dy++) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= src.height) continue;
                    for (int dx = -radius; dx <= radius; dx++) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= w) continue;
                        sum += src.data[yy * w + xx] & 0xFF;
                        n++;
                    }
                }
                out.data[y * w + x] = (byte) (sum / n);
            }
        }
        return out;
    }

    /** 装回 PDF：页数、页尺寸要对得上原页的物理尺寸。 */
    private static boolean checkPdf() throws Exception {
        Path target = Path.of("build/selfcheck/5_pack.pdf");
        Files.deleteIfExists(target);
        try (PdfPackager pack = new PdfPackager(false, 0.9f)) {
            GrayImage thumb = syntheticPage(6, 14, false).downscale(8);
            pack.addPage(thumb, 595.28f, 841.89f);
            pack.addPage(thumb, 841.89f, 595.28f);
            pack.addPage(thumb, 595.28f, 841.89f);
            pack.save(target);
        }
        try (var doc = org.apache.pdfbox.Loader.loadPDF(target.toFile())) {
            boolean pass = doc.getNumberOfPages() == 3;
            var box = doc.getPage(1).getMediaBox();
            pass &= Math.abs(box.getWidth() - 841.89f) < 2 && Math.abs(box.getHeight() - 595.28f) < 2;
            System.out.printf("%-12s : 页数 %d 期望 3 第2页 %.0fx%.0fpt -> %s%n",
                    "PDF打包", doc.getNumberOfPages(), box.getWidth(), box.getHeight(),
                    pass ? "PASS" : "FAIL");
            return pass;
        }
    }

    /**
     * 多类型输入：目录按自然序、多页 TIFF 逐帧展开、CBZ 按包内名字自然序、
     * 不支持的格式记警告而不是崩掉。
     */
    private static boolean checkSources() throws Exception {
        Path root = Path.of("build", "selfcheck", "sources");
        Files.createDirectories(root);
        GrayImage page = syntheticPage(0, 12, false);

        // 1) 目录：page1/page2/page10 的自然序 + 一个不支持的 .heic
        Path dir = root.resolve("dir");
        wipe(dir);
        Files.createDirectories(dir);
        OutputWriter.write(page, dir.resolve("page10.png"), "png", 1f);
        OutputWriter.write(page, dir.resolve("page2.png"), "png", 1f);
        OutputWriter.write(page, dir.resolve("page1.png"), "png", 1f);
        Files.writeString(dir.resolve("photo.heic"), "x");
        List<String> dirOrder = new ArrayList<>();
        Sources dirSrc = new Sources(new Sources.Opts(false, 1, 0, null, true, 150, true));
        dirSrc.scan(dir, it -> dirOrder.add("p" + it.pageNo() + ":" + it.baseName()));
        boolean dirPass = dirOrder.equals(List.of("p1:page1", "p2:page2", "p3:page10"))
                && dirSrc.warnings().size() == 1;
        System.out.printf("%-12s : 顺序 %s 警告 %d -> %s%n",
                "目录自然序", dirOrder, dirSrc.warnings().size(), dirPass ? "PASS" : "FAIL");

        // 2) 多页 TIFF：3 帧要出 3 页，页号 1..3
        Path tif = root.resolve("multi.tif");
        javax.imageio.ImageWriter tw = javax.imageio.ImageIO
                .getImageWritersByFormatName("tiff").next();
        try (javax.imageio.stream.ImageOutputStream ios =
                     javax.imageio.ImageIO.createImageOutputStream(tif.toFile())) {
            tw.setOutput(ios);
            tw.prepareWriteSequence(null);
            for (int i = 0; i < 3; i++) {
                tw.writeToSequence(new javax.imageio.IIOImage(
                        page.toBufferedImage(), null, null), tw.getDefaultWriteParam());
            }
            tw.endWriteSequence();
        } finally {
            tw.dispose();
        }
        List<String> tifOrder = new ArrayList<>();
        new Sources(new Sources.Opts(false, 1, 0, null, true, 150, true))
                .scan(tif, it -> tifOrder.add("p" + it.pageNo()));
        boolean tifPass = tifOrder.equals(List.of("p1", "p2", "p3"));
        System.out.printf("%-12s : 帧 %s -> %s%n", "多页TIFF", tifOrder, tifPass ? "PASS" : "FAIL");

        // 3) CBZ：包内条目写成 p10/p1/p2，输出要按 p1/p2/p10
        Path cbz = root.resolve("book.cbz");
        try (java.util.zip.ZipOutputStream zos =
                     new java.util.zip.ZipOutputStream(Files.newOutputStream(cbz))) {
            for (String n : new String[]{"p10.png", "p1.png", "p2.png"}) {
                zos.putNextEntry(new java.util.zip.ZipEntry(n));
                javax.imageio.ImageIO.write(page.toBufferedImage(), "png", zos);
                zos.closeEntry();
            }
        }
        List<String> cbzNames = new ArrayList<>();
        new Sources(new Sources.Opts(false, 1, 0, null, true, 150, true))
                .scan(cbz, it -> cbzNames.add(it.pageNo() + ":" + it.baseName()));
        boolean cbzPass = cbzNames.size() == 3
                && cbzNames.get(0).startsWith("1:book")
                && cbzNames.get(2).equals("3:book");
        System.out.printf("%-12s : %s -> %s%n", "CBZ", cbzNames, cbzPass ? "PASS" : "FAIL");

        // 4) CB7/7z：顺序读包，两页
        Path cb7 = root.resolve("book.cb7");
        try (var sevenZ = new org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(
                cb7.toFile())) {
            for (String n : new String[]{"p01.png", "p02.png"}) {
                var entry = new org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry();
                entry.setName(n);
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(page.toBufferedImage(), "png", baos);
                byte[] bytes = baos.toByteArray();
                entry.setSize(bytes.length);
                sevenZ.putArchiveEntry(entry);
                sevenZ.write(bytes);
                sevenZ.closeArchiveEntry();
            }
        }
        List<String> cb7Names = new ArrayList<>();
        new Sources(new Sources.Opts(false, 1, 0, null, true, 150, true))
                .scan(cb7, it -> cb7Names.add("p" + it.pageNo()));
        boolean cb7Pass = cb7Names.equals(List.of("p1", "p2"));
        System.out.printf("%-12s : %s -> %s%n", "CB7/7z", cb7Names, cb7Pass ? "PASS" : "FAIL");

        return dirPass && tifPass && cbzPass && cb7Pass;
    }

    /** 清掉上一次跑留下的样张，避免旧文件混进这一轮的目录。 */
    private static void wipe(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * 版面结构：双栏页要分出 2 栏、栏缝落在两栏之间、页眉是跨栏块（col=-1）；
     * 单栏页不能被切成多栏。
     */
    private static boolean checkLayout() {
        GrayImage twoCol = GrayImage.from(MakeInputs.twoColumnPage());
        LayoutAnalyzer.Result r2 = LayoutAnalyzer.analyze(twoCol, null, false);
        boolean twoPass = r2.columns() == 2 && r2.multi();
        int gutterLo = Integer.MAX_VALUE;
        int gutterHi = -1;
        if (twoPass) {
            gutterLo = r2.cols().get(0).box().x1();
            gutterHi = r2.cols().get(1).box().x0();
            twoPass &= gutterHi > gutterLo
                    && gutterLo > twoCol.width * 0.30 && gutterHi < twoCol.width * 0.85;
            for (LayoutAnalyzer.Column c : r2.cols()) {
                twoPass &= c.lines().size() >= 8;
            }
        }
        boolean hasSpan = false;
        for (LayoutAnalyzer.Line l : r2.lines()) {
            if (l.col() == -1) hasSpan = true;
        }
        twoPass &= hasSpan;
        System.out.printf("%-14s : 栏=%d 行=%d 缝=%d..%d 跨栏行=%s -> %s%n",
                "双栏版面", r2.columns(), r2.lines().size(), gutterLo, gutterHi,
                hasSpan, twoPass ? "PASS" : "FAIL");

        LayoutAnalyzer.Result r1 = LayoutAnalyzer.analyze(syntheticPage(0, 14, false), null, false);
        boolean onePass = r1.columns() == 1 && !r1.multi() && r1.lines().size() >= 8;
        System.out.printf("%-14s : 栏=%d 行=%d -> %s%n",
                "单栏版面", r1.columns(), r1.lines().size(), onePass ? "PASS" : "FAIL");

        // 图文混排：插图不能被算成文字行（否则 OCR 会去读照片），且要单独给出图块外框
        LayoutAnalyzer.Result withPhoto = LayoutAnalyzer.analyze(syntheticPage(0, 14, true), null, false);
        boolean photoBlock = withPhoto.blocks().size() >= 1 && withPhoto.columns() == 1;
        if (photoBlock) {
            LayoutAnalyzer.Box b = withPhoto.blocks().get(0);
            photoBlock = b.y0() > 2400 && b.y1() < 3300 && b.x1() - b.x0() > 600;
        }
        System.out.printf("%-14s : 图块=%d 首块=%s 行=%d -> %s%n",
                "图文混排", withPhoto.blocks().size(),
                withPhoto.blocks().isEmpty() ? "-" : withPhoto.blocks().get(0).toString(),
                withPhoto.lines().size(), photoBlock ? "PASS" : "FAIL");

        // 90° 旋转的文字块（画册职员表、竖排诗行）：页面上半是正常横排、中间插一块转 90° 的
        // 文字，要把那块单独认出来，不能让它把整页当成一段巨型文字行。
        // 反向也要成立：正着的正文页不能报出竖排，否则正常页会被下游整块转一圈。
        GrayImage turned = mixedRotatedBlock(240);
        try {
            javax.imageio.ImageIO.write(turned.toBufferedImage(), "png",
                    Path.of("build", "selfcheck", "7_rotated.png").toFile());
        } catch (Exception ignored) {
            // 落盘失败不影响断言
        }
        LayoutAnalyzer.Result rv = LayoutAnalyzer.analyze(turned, null, false);
        int vtext = 0;
        for (LayoutAnalyzer.Line l : rv.lines()) {
            if ("vtext".equals(l.kind())) vtext++;
        }
        int upright = 0;
        for (LayoutAnalyzer.Line l : r1.lines()) {
            if ("vtext".equals(l.kind())) upright++;
        }
        boolean rotPass = vtext >= 3 && upright == 0;
        System.out.printf("%-14s : 竖排块=%d 栏=%d 行=%d / 正页误报=%d [%dx%d %s] -> %s%n",
                "旋转文字块", vtext, rv.columns(), rv.lines().size(), upright,
                turned.width, turned.height, rv.note(), rotPass ? "PASS" : "FAIL");

        return twoPass && onePass && photoBlock && rotPass;
    }

    /** 空白页（底色 level）＋顶部几行横排正文＋中间一块转 90° 的文字块。 */
    private static GrayImage mixedRotatedBlock(int paper) {
        int w = 2480;
        int h = 3508;
        GrayImage page = new GrayImage(w, h);
        java.util.Arrays.fill(page.data, (byte) paper);
        // 顶部 4 行正常横排
        for (int i = 0; i < 4; i++) {
            int y = 220 + i * 70;
            for (int yy = y; yy < y + 30; yy++) {
                for (int x = 260; x < 2260; x++) page.data[yy * w + x] = 40;
            }
        }
        // 一块 640x220 的横排文字，旋转 90° 后贴到页面中部
        GrayImage block = new GrayImage(640, 220);
        java.util.Arrays.fill(block.data, (byte) paper);
        for (int i = 0; i < 5; i++) {
            int y = 16 + i * 41;
            for (int yy = y; yy < y + 18; yy++) {
                for (int x = 20; x < 600; x++) block.data[yy * 640 + x] = 40;
            }
        }
        GrayImage turned = rotateQuarter(block);
        int ox = 900;
        int oy = 1400;
        for (int y = 0; y < turned.height; y++) {
            for (int x = 0; x < turned.width; x++) {
                page.data[(oy + y) * w + ox + x] = turned.data[y * turned.width + x];
            }
        }
        return page;
    }

    /** 纯底色页。 */
    private static GrayImage page(int level) {
        GrayImage p = new GrayImage(2480, 3508);
        java.util.Arrays.fill(p.data, (byte) level);
        return p;
    }

    /** 整页顺时针转 90°（画册里的职员表就是这个样子）：直接转字节，不经过 Graphics2D。
     *  走 drawImage 会让 TYPE_BYTE_GRAY 的线性灰度被当 sRGB 抬亮，字会变成浅灰、墨迹判据全失效。 */
    private static GrayImage rotateQuarter(GrayImage src) {
        int w = src.height;
        int h = src.width;
        GrayImage out = new GrayImage(w, h);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out.data[y * w + x] = src.data[(src.height - 1 - x) * src.width + y];
            }
        }
        return out;
    }

    /** 原生文字层：文字与逐行外框要能按行取到，坐标落回页面点空间。 */
    private static boolean checkTextLayer() throws Exception {
        Path pdf = Path.of("build", "selfcheck", "6_native.pdf");
        Files.createDirectories(pdf.getParent());
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage(
                    org.apache.pdfbox.pdmodel.common.PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                var font = new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
                cs.setFont(font, 12);
                cs.beginText();
                cs.newLineAtOffset(72, 720);
                cs.showText("Hello layout line one");
                cs.endText();
                cs.beginText();
                cs.newLineAtOffset(72, 700);
                cs.showText("Second line of the page");
                cs.endText();
            }
            doc.save(pdf.toFile());
        }
        List<PdfText.Line> lines;
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf.toFile())) {
            lines = PdfText.lines(doc, 1);
        }
        boolean pass = lines.size() >= 2;
        if (pass) {
            PdfText.Line first = lines.get(0);
            // y 自上向下：基线 720pt（自下向上）= 842-720 = 122pt（自上向下）
            pass = first.text().contains("Hello")
                    && Math.abs(first.x0() - 72) <= 2
                    && first.y1() > 110 && first.y0() < 130;
            System.out.printf("%-12s : 行数 %d 首行 \"%s\" x0=%.1f y=[%.1f,%.1f] -> %s%n",
                    "原生文字层", lines.size(), first.text(), first.x0(), first.y0(),
                    first.y1(), pass ? "PASS" : "FAIL");
        } else {
            System.out.printf("%-12s : 行数 %d -> FAIL%n", "原生文字层", lines.size());
        }
        return pass;
    }

    /**
     * 双页切分后的坐标映射：右半页里的点，要能换回原页（整幅画布）上的正确位置。
     */
    private static boolean checkSplitTransform() {
        int w = 3508;
        int h = 2480;
        int cut = 1754;
        double angle = 2.5;
        PageTransform left = new PageTransform(w, h, 0, w, h, angle, w, h, cut, h, -1, -1, 300);
        PageTransform right = new PageTransform(w, h, 0, w, h, angle, w, h, w - cut, h,
                cut, 0, 300);
        // 右半页坐标 (100,300) -> 整幅画布 (cut+100,300) -> 反旋回原页
        double[] got = right.mapPoint(100, 300);
        double[] desk = {cut + 100, 300};
        double[] want = rotateBack(desk, angle, w / 2.0, h / 2.0);
        double dx = got[0] - want[0];
        double dy = got[1] - want[1];
        double err = Math.hypot(dx, dy);
        // 左半页偏移为 0，映射路径与普通整页相同
        double[] gotL = left.mapPoint(100, 300);
        double[] deskL = {100, 300};
        double[] wantL = rotateBack(deskL, angle, w / 2.0, h / 2.0);
        double errL = Math.hypot(gotL[0] - wantL[0], gotL[1] - wantL[1]);
        boolean pass = err < 1.0 && errL < 1.0;
        System.out.printf("%-12s : 右半(100,300)->(%.1f,%.1f) 期望(%.1f,%.1f) 偏差 %.2fpx / 左半 %.2fpx -> %s%n",
                "拆分坐标", got[0], got[1], want[0], want[1], err, errL, pass ? "PASS" : "FAIL");
        return pass;
    }

    /** 与 PageTransform 内部一致的逆变换，用来生成期望值。 */
    private static double[] rotateBack(double[] p, double angleDeg, double fx, double fy) {
        double a = Math.toRadians(-angleDeg);
        double dx = p[0] - fx;
        double dy = p[1] - fy;
        return new double[]{Math.cos(a) * dx - Math.sin(a) * dy + fx,
                Math.sin(a) * dx + Math.cos(a) * dy + fy};
    }

    /**
     * EXIF 方向：在左上角放一个黑块，按方向变换后看黑块落到哪个角。
     * 方向搞反（顺/逆时针）是最容易出而又最难肉眼发现的错，所以逐值断言。
     */
    private static boolean checkExif() throws Exception {
        int w = 200;
        int h = 300;
        int marker = 24;
        GrayImage src = new GrayImage(w, h);
        for (int i = 0; i < src.data.length; i++) src.data[i] = (byte) 240;
        for (int y = 0; y < marker; y++) {
            for (int x = 0; x < marker; x++) src.data[y * w + x] = (byte) 20;
        }

        // 每个方向下，源左上角应落到的角
        String[] expect = {null, "TL", "TR", "BR", "BL", "TL", "TR", "BR", "BL"};
        boolean pass = true;
        for (int o = 2; o <= 8; o++) {
            GrayImage out = ExifOrientation.apply(src, o);
            boolean swap = o >= 5;
            int ow = swap ? h : w;
            int oh = swap ? w : h;
            if (out.width != ow || out.height != oh) {
                System.out.printf("%-12s : 方向 %d 尺寸 %dx%d 期望 %dx%d -> FAIL%n",
                        "EXIF方向", o, out.width, out.height, ow, oh);
                pass = false;
                continue;
            }
            String landed = cornerOfDark(out, marker);
            boolean okOne = expect[o].equals(landed);
            if (!okOne) {
                System.out.printf("%-12s : 方向 %d 黑块落在 %s 期望 %s -> FAIL%n",
                        "EXIF方向", o, landed, expect[o]);
                pass = false;
            }
        }
        if (pass) System.out.printf("%-12s : 方向 2~8 黑块落点全部正确 -> PASS%n", "EXIF方向");

        // 解析：写一个带 Orientation=6 的 JPEG，再读回来
        Path tmp = Files.createTempFile("pagedesk-exif", ".jpg");
        try {
            BufferedImage rgb = new BufferedImage(120, 160, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = rgb.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 120, 160);
            g.dispose();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            ImageIO.write(rgb, "jpg", bos);
            byte[] jpeg = bos.toByteArray();
            byte[] app1 = MakeSamples.app1Segment(6);
            byte[] merged = new byte[jpeg.length + app1.length];
            System.arraycopy(jpeg, 0, merged, 0, 2);
            System.arraycopy(app1, 0, merged, 2, app1.length);
            System.arraycopy(jpeg, 2, merged, 2 + app1.length, jpeg.length - 2);
            Files.write(tmp, merged);
            int parsed = ExifOrientation.read(tmp);
            boolean readOk = parsed == 6;
            System.out.printf("%-12s : APP1 解析 Orientation=%d 期望 6 -> %s%n",
                    "EXIF解析", parsed, readOk ? "PASS" : "FAIL");
            pass &= readOk;
        } finally {
            Files.deleteIfExists(tmp);
        }
        return pass;
    }

    /** 判断暗块落在哪个角，返回 TL/TR/BL/BR（都亮返回 none）。 */
    private static String cornerOfDark(GrayImage img, int marker) {
        int m = Math.max(4, marker);
        boolean tl = darkAt(img, 0, 0, m);
        boolean tr = darkAt(img, img.width - m, 0, m);
        boolean bl = darkAt(img, 0, img.height - m, m);
        boolean br = darkAt(img, img.width - m, img.height - m, m);
        if (tl) return "TL";
        if (tr) return "TR";
        if (bl) return "BL";
        if (br) return "BR";
        return "none";
    }

    private static boolean darkAt(GrayImage img, int x0, int y0, int size) {
        int dark = 0;
        int total = 0;
        for (int y = y0; y < Math.min(y0 + size, img.height); y++) {
            for (int x = x0; x < Math.min(x0 + size, img.width); x++) {
                if ((img.data[y * img.width + x] & 0xFF) < 100) dark++;
                total++;
            }
        }
        return total > 0 && dark > total * 0.5;
    }

    private static GrayImage syntheticPage(int noiseAmp, int lineCount, boolean withPhoto) {
        return syntheticPage(noiseAmp, lineCount,
                withPhoto ? new int[]{1300, 2560, 2180, 3150} : null);
    }

    /** @param photo 照片块 x0,y0,x1,y1；null 表示不放照片。 */
    private static GrayImage syntheticPage(int noiseAmp, int lineCount, int[] photo) {
        BufferedImage rgb = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setColor(new Color(238, 238, 236));
        g.fillRect(0, 0, W, H);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(28, 28, 30));
        g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 26));

        String[] lines = {
                "第 4 章  传输层协议",
                "4.1 可靠传输的基本原理",
                "TCP 通过序号、确认与超时重传，在不可靠的 IP 之上提供",
                "面向连接的可靠字节流服务。拥塞控制包含慢启动、拥塞避免、",
                "快重传与快恢复四个部分，窗口随 ACK 节奏逐步增大。",
                "4.2 流量控制与滑动窗口",
                "接收方通过 rwnd 通告可用缓冲，发送方据此限制未确认数据量；",
                "零窗口探测保证在窗口关闭后仍能恢复传输，避免死锁。",
                "4.3 连接管理",
                "三次握手建立连接，四次挥手释放连接，TIME_WAIT 状态需要",
                "等待 2MSL 以确保旧报文在网络中消失。",
        };
        int y = 300;
        for (int i = 0; i < lineCount; i++) {
            g.drawString(lines[i % lines.length], 250 + (i % 3) * 6, y);
            y += 78;
        }
        g.setFont(new Font("Microsoft YaHei", Font.BOLD, 42));
        g.drawString("计算机网络  第 8 版", 250, 200);

        if (photo != null) {
            Random rnd = new Random(7);
            int px0 = photo[0];
            int py0 = photo[1];
            int px1 = photo[2];
            int py1 = photo[3];
            for (int yy = py0; yy < Math.min(H, py1); yy++) {
                for (int xx = px0; xx < Math.min(W, px1); xx++) {
                    int v = 70 + (int) (90.0 * (xx - px0) / (px1 - px0)) + rnd.nextInt(24);
                    rgb.setRGB(xx, yy, new Color(v, v + 4, v + 10).getRGB());
                }
            }
        }
        g.dispose();

        GrayImage gray = GrayImage.from(rgb);
        // 模拟扫描：左暗右亮的照明梯度 + 装订阴影 + 传感器噪点
        Random noiseRnd = new Random(11);
        for (int yy = 0; yy < H; yy++) {
            int row = yy * W;
            for (int xx = 0; xx < W; xx++) {
                double illum = 0.80 + 0.20 * ((double) xx / W);
                double gutter = 1.0 - 0.16 * Math.exp(-Math.pow(xx - W * 0.055, 2)
                        / (2 * Math.pow(W * 0.035, 2)));
                int v = (int) Math.round((gray.data[row + xx] & 0xFF) * illum * gutter)
                        + noiseRnd.nextInt(2 * noiseAmp + 1) - noiseAmp;
                gray.data[row + xx] = (byte) GrayImage.clamp(v);
            }
        }
        return gray;
    }

    /** 整页插图：白纸上一块连续渐变照片，没有任何文字行——这是最容易被误判的页型。 */
    private static GrayImage syntheticPhotoPage() {
        GrayImage img = new GrayImage(W, H);
        Random rnd = new Random(3);
        int left = 340;
        int top = 520;
        int right = W - 340;
        int bottom = H - 520;
        for (int y = 0; y < img.height; y++) {
            int row = y * img.width;
            for (int x = 0; x < img.width; x++) {
                if (x < left || x >= right || y < top || y >= bottom) {
                    img.data[row + x] = (byte) 236;
                    continue;
                }
                int v = 55 + (int) (110.0 * (x - left) / (right - left))
                        + (int) (40.0 * (y - top) / (bottom - top)) + rnd.nextInt(26) - 13;
                img.data[row + x] = (byte) GrayImage.clamp(v);
            }
        }
        return img;
    }
    /**
     * 透视校正：造一张"深色桌面上斜拍的一页"（梯形纸面 + 纸面上的横排文字），
     * 断言四角检测误差、拉正后的尺寸、以及拉正图四角是否都落在纸面上。
     */
    private static boolean checkPerspective() throws IOException {
        int w = 620;
        int h = 820;
        GrayImage src = new GrayImage(w, h);
        double[] qx = {72, 552, 584, 40};
        double[] qy = {44, 70, 780, 790};
        Random rnd = new Random(7);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean paper = insideQuad(qx, qy, x, y);
                int base = paper ? 232 : 58;
                src.data[y * w + x] = (byte) GrayImage.clamp(base + rnd.nextInt(9) - 4);
            }
        }
        // 文字行画在"纸面坐标"里（四角的双线性参数化），这样它们在照片里是随纸倾斜的，
        // 拉正之后才会真正变回水平线——否则样张看着像校正失败。
        for (double v = 0.16; v < 0.86; v += 0.052) {
            for (double u = 0.07; u <= 0.93; u += 0.0015) {
                double x = (1 - u) * (1 - v) * qx[0] + u * (1 - v) * qx[1]
                        + u * v * qx[2] + (1 - u) * v * qx[3];
                double y = (1 - u) * (1 - v) * qy[0] + u * (1 - v) * qy[1]
                        + u * v * qy[2] + (1 - u) * v * qy[3];
                int ix = (int) Math.round(x);
                int iy = (int) Math.round(y);
                if (ix >= 1 && iy >= 1 && ix < w - 1 && iy < h - 1) {
                    src.data[iy * w + ix] = (byte) 46;
                    src.data[(iy + 1) * w + ix] = (byte) 46;
                }
            }
        }
        ImageIO.write(src.toBufferedImage(), "png", Path.of("build/selfcheck/8_perspective.png").toFile());

        QuadDetector.Quad q = QuadDetector.detect(src);
        if (q == null) {
            System.out.printf("%-12s : 没检出页面四边 -> FAIL%n", "透视校正");
            return false;
        }
        double maxErr = 0;
        for (int i = 0; i < 4; i++) {
            maxErr = Math.max(maxErr, Math.hypot(q.xs()[i] - qx[i], q.ys()[i] - qy[i]));
        }
        GrayImage fixed = Perspective.warp(src, q);
        boolean cornersOnPaper = fixed != null
                && fixed.get(2, 2) > 150 && fixed.get(fixed.width - 3, 2) > 150
                && fixed.get(2, fixed.height - 3) > 150
                && fixed.get(fixed.width - 3, fixed.height - 3) > 150;
        if (fixed != null) {
            ImageIO.write(fixed.toBufferedImage(), "png", Path.of("build/selfcheck/8_perspective_fixed.png").toFile());
        }
        boolean pass = maxErr <= 6.0 && fixed != null && cornersOnPaper;
        System.out.printf("%-12s : 角点误差 %.1fpx 覆盖率 %.0f%% 拉正 %s 四角均在纸上=%s -> %s%n",
                "透视校正", maxErr, q.coverage(w, h) * 100,
                fixed == null ? "-" : fixed.width + "x" + fixed.height,
                cornersOnPaper, pass ? "PASS" : "FAIL");
        return pass;
    }

    /** 点是否在凸/凹四边形内（射线交叉法）。 */
    private static boolean insideQuad(double[] qx, double[] qy, double x, double y) {
        boolean in = false;
        for (int i = 0, j = 3; i < 4; j = i++) {
            if ((qy[i] > y) != (qy[j] > y)
                    && x < (qx[j] - qx[i]) * (y - qy[i]) / (qy[j] - qy[i]) + qx[i]) {
                in = !in;
            }
        }
        return in;
    }
    /**
     * 图文混排页的白底净化：纸底要压白，照片块要原样保住，正文墨色不能被洗掉。
     * 四条断言分别守：小图的正常路径、30%~55% 这一档（auto 会把它解析成 photo）、
     * 超过 55% 的整版插图不被误压、--no-clean 时像素一个都不动。
     */
    private static boolean checkMixedClean() throws IOException {
        boolean ok = true;

        // 1) 一段文字 + 一张小图（占比约 6%）：默认档
        GrayImage page = syntheticPage(6, 34, true);
        ImageIO.write(page.toBufferedImage(), "png",
                Path.of("build/selfcheck/9_mixed.png").toFile());
        GrayImage work = new GrayImage(page.width, page.height, page.data.clone());
        Pipeline.Outcome out = Pipeline.process(work,
                new Pipeline.Options(false, 10, false, true, false, 0, "text", false, false));
        ImageIO.write(out.image().toBufferedImage(), "png",
                Path.of("build/selfcheck/9_mixed_clean.png").toFile());
        double before = regionMean(page, 320, 900, 640, 1400);
        double after = regionMean(out.image(), 320, 900, 640, 1400);
        double photoDiff = regionMeanDiff(page, out.image(), 1420, 2650, 2100, 3100);
        int inkMin = regionMin(out.image(), 250, 150, 1250, 1700);
        boolean pass = out.cleaned() && after >= before + 10 && photoDiff <= 8 && inkMin <= 90;
        System.out.printf("%-12s : 纸底 %.0f -> %.0f  照片块改动 %.1f 灰度  正文最暗 %d  压平=%s -> %s%n",
                "混排页净化", before, after, photoDiff, inkMin, out.cleaned(), pass ? "PASS" : "FAIL");
        ok &= pass;

        // 2) 通栏半页插图（占比约 35%）：auto 预设会把它解析成 photo，
        //    但混排净化正是为这一档做的，不能因为解析结果被跳过
        GrayImage wide = syntheticPage(6, 18, new int[]{280, 1750, 2200, 3350});
        ImageIO.write(wide.toBufferedImage(), "png",
                Path.of("build/selfcheck/9_mixed_wide.png").toFile());
        GrayImage wideWork = new GrayImage(wide.width, wide.height, wide.data.clone());
        Pipeline.Outcome wideOut = Pipeline.process(wideWork,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, false));
        ImageIO.write(wideOut.image().toBufferedImage(), "png",
                Path.of("build/selfcheck/9_mixed_wide_clean.png").toFile());
        double wideBefore = regionMean(wide, 320, 900, 640, 1400);
        double wideAfter = regionMean(wideOut.image(), 320, 900, 640, 1400);
        double widePhoto = regionMeanDiff(wide, wideOut.image(), 400, 1900, 2100, 3200);
        boolean widePass = wideOut.cleaned() && wideAfter >= wideBefore + 10 && widePhoto <= 8
                && wideOut.note().contains("保护图块");
        System.out.printf("%-12s : 预设=%s 纸底 %.0f -> %.0f  照片块改动 %.1f 灰度  备注 %s -> %s%n",
                "混排页净化(auto)", wideOut.presetUsed(), wideBefore, wideAfter, widePhoto,
                wideOut.note().isEmpty() ? "-" : wideOut.note(), widePass ? "PASS" : "FAIL");
        ok &= widePass;

        // 3) 整版插图（占比约 74%，主体就是图）：不该压平，像素一个都别动
        GrayImage bleed = syntheticPage(6, 6, new int[]{180, 240, 2300, 3280});
        GrayImage bleedWork = new GrayImage(bleed.width, bleed.height, bleed.data.clone());
        Pipeline.Outcome bleedOut = Pipeline.process(bleedWork,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, false));
        double bleedDiff = regionMeanDiff(bleed, bleedOut.image(), 0, 0, bleed.width, bleed.height);
        boolean bleedPass = !bleedOut.cleaned() && bleedDiff == 0.0;
        System.out.printf("%-12s : 压平=%s  全页改动 %.2f 灰度  备注 %s -> %s%n",
                "整版插图保护", bleedOut.cleaned(), bleedDiff,
                bleedOut.note().isEmpty() ? "-" : bleedOut.note(), bleedPass ? "PASS" : "FAIL");
        ok &= bleedPass;

        // 4) --no-clean：开关关掉就完全不动
        GrayImage off = syntheticPage(6, 34, true);
        GrayImage offWork = new GrayImage(off.width, off.height, off.data.clone());
        Pipeline.Outcome offOut = Pipeline.process(offWork,
                new Pipeline.Options(false, 10, false, false, false, 0, "text", false, false));
        double offDiff = regionMeanDiff(off, offOut.image(), 0, 0, off.width, off.height);
        boolean offPass = !offOut.cleaned() && offDiff == 0.0;
        System.out.printf("%-12s : 压平=%s  全页改动 %.2f 灰度 -> %s%n",
                "不净化开关", offOut.cleaned(), offDiff, offPass ? "PASS" : "FAIL");
        return ok && offPass;
    }

    /**
     * 印刷品还原（--profile print）：目标不是"干净"，是"看不出扫描过"。
     * 合成一张脏扫描页——照明梯度 + 装订阴影 + 噪点（由 syntheticPage 提供），
     * 再补上背面透印和页边灰尘点，然后要求：
     * 纸面纯 255、透印消失、正文核心到 0、灰尘点被剔掉、照片一个像素不动、
     * 且边缘仍是连续灰阶（不许二值化，否则 300dpi 下笔画会有台阶）。
     */
    private static boolean checkPrintRestore() throws IOException {
        GrayImage dirty = syntheticPage(6, 26, true);
        int[] dust = {300, 3390, 700, 3420, 1100, 3360, 520, 3440, 980, 3404};
        // 背面透印：正文下方一段"隔着的字"，亮度约为当地纸面 88%（真实透印常见 0.85~0.93）
        for (int y = 2540; y < 3100; y++) {
            for (int x = 260; x < 1250; x++) {
                int rel = (y - 2540) % 78;
                if (rel >= 28) continue;
                if ((x / 40) % 7 == 0) continue;   // 断字缝，透印不会是整条
                int row = y * W + x;
                dirty.data[row] = (byte) GrayImage.clamp((dirty.data[row] & 0xFF) * 88 / 100);
            }
        }
        // 灰尘点：页脚空白处的孤立黑点（1~2px）
        for (int i = 0; i < dust.length; i += 2) {
            int px = dust[i];
            int py = dust[i + 1];
            dirty.data[py * W + px] = (byte) 35;
            if (i % 4 == 0) dirty.data[py * W + px + 1] = (byte) 60;
        }
        ImageIO.write(dirty.toBufferedImage(), "png",
                Path.of("build/selfcheck/10_print_dirty.png").toFile());

        GrayImage work = new GrayImage(dirty.width, dirty.height, dirty.data.clone());
        Pipeline.Outcome out = Pipeline.process(work,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, true));
        ImageIO.write(out.image().toBufferedImage(), "png",
                Path.of("build/selfcheck/10_print_clean.png").toFile());

        // 页边空白：应当整块纯白
        int paperMin = regionMin(out.image(), 300, 3200, 1200, 3290);
        // 透印区：处理前有淡字，处理后连最暗处都要逼近纯白
        int ghostBefore = regionMin(dirty, 300, 2560, 900, 3100);
        int ghostAfter = regionMin(out.image(), 300, 2560, 900, 3100);
        // 正文：核心该到 0，边缘该留灰（不是二值化）
        int inkMin = regionMin(out.image(), 250, 300, 1250, 1300);
        long mid = regionCount(out.image(), 250, 300, 1250, 1300, 200, true)
                - regionCount(out.image(), 250, 300, 1250, 1300, 20, true);
        long inkBefore = regionCount(dirty, 250, 300, 1250, 1300, 128, true);
        long inkAfter = regionCount(out.image(), 250, 300, 1250, 1300, 128, true);
        // 照片块：内部一个像素都不该动
        double photoDiff = regionMeanDiff(dirty, out.image(), 1450, 2700, 2050, 3050);
        // 紧贴照片的纸必须纯白（掩膜按 32px 图块取整会在这儿留一道灰框），照片本身不许被啃掉
        int nearPhotoMin = regionMin(out.image(), 1281, 2700, 1300, 3000);
        double photoFull = regionMeanDiff(dirty, out.image(), 1300, 2560, 2180, 3150);
        boolean dustGone = true;
        for (int i = 0; i < dust.length; i += 2) {
            int v = out.image().data[dust[i + 1] * W + dust[i]] & 0xFF;
            if (v < 250) dustGone = false;
        }
        boolean pass = out.cleaned() && "print".equals(out.presetUsed())
                && paperMin == 255 && ghostAfter >= 250 && inkMin <= 5
                && inkAfter >= inkBefore * 0.5 && inkAfter <= inkBefore * 2
                && mid > 0 && photoDiff <= 8 && dustGone
                && nearPhotoMin == 255 && photoFull <= 2;
        System.out.printf("%-14s : 纸面 %d  透印 %d->%d  正文最暗 %d  墨量 %d/%d  边缘灰阶 %d  照片 %.1f/贴边纸 %d  灰尘=%s -> %s%n",
                "印刷还原", paperMin, ghostBefore, ghostAfter, inkMin, inkAfter, inkBefore,
                mid, photoFull, nearPhotoMin, dustGone ? "清" : "留", pass ? "PASS" : "FAIL");

        // 白点可调：调高到 235，淡透印会重新露出来（纸面仍纯白）——证明阈值真的是个旋钮，
// 也说明"想把极淡的东西留住"要付纸面不那么干净的代价
        GrayImage looseWork = new GrayImage(dirty.width, dirty.height, dirty.data.clone());
        Pipeline.Outcome loose = Pipeline.process(looseWork,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, true, 235, 85));
        int looseGhost = regionMin(loose.image(), 300, 2560, 900, 3100);
        int loosePaper = regionMin(loose.image(), 300, 3200, 1200, 3290);
        boolean knobPass = loose.cleaned() && loosePaper == 255
                && looseGhost < ghostAfter && looseGhost >= 200;
        System.out.printf("%-14s : 白点 235 透印 %d（默认 210 时 %d） 纸面 %d -> %s%n",
                "印刷还原(白点)", looseGhost, ghostAfter, loosePaper, knobPass ? "PASS" : "FAIL");

        // 5) 图块贴到页面右下角：图块数按 ceil 算，矩形会超出图像 31px，
//    收边时按越界坐标取像素曾经直接数组越界崩掉（Index out of bounds）
        GrayImage edge = syntheticPage(6, 6, new int[]{1900, 3200, W - 1, H - 1});
        GrayImage edgeWork = new GrayImage(edge.width, edge.height, edge.data.clone());
        Pipeline.Outcome edgeOut;
        try {
            edgeOut = Pipeline.process(edgeWork,
                    new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, true));
        } catch (RuntimeException e) {
            System.out.printf("%-14s : 抛异常 %s -> FAIL%n", "贴边图块", e.getMessage());
            return false;
        }
        boolean edgePass = edgeOut.image() != null;
        System.out.printf("%-14s : 图块贴右下角 压平=%s -> %s%n",
                "贴边图块", edgeOut.cleaned(), edgePass ? "PASS" : "FAIL");

        // --no-clean 时 print 档也只是纠斜，不该碰像素
        GrayImage offWork = new GrayImage(dirty.width, dirty.height, dirty.data.clone());
        Pipeline.Outcome off = Pipeline.process(offWork,
                new Pipeline.Options(false, 10, false, false, false, 0, "auto", false, true));
        double offDiff = regionMeanDiff(dirty, off.image(), 0, 0, W, H);
        boolean offPass = !off.cleaned() && offDiff == 0.0;
        System.out.printf("%-14s : 压平=%s  全页改动 %.2f 灰度 -> %s%n",
                "印刷还原(关)", off.cleaned(), offDiff, offPass ? "PASS" : "FAIL");
        return pass && knobPass && edgePass && offPass;
    }

    /**
     * 宽装订阴影（--profile print）：比局部纸底搜索半径（约 1cm）还宽的一条暗带。
     *
     * 这一档以前是不动的：暗带里找不到亮纸，局部纸底就等于暗带自己；更糟的是掩膜把
     * "整块比纸暗"的图块判成深色插图保护下来，于是那条既不刷白也不变黑（实测 370px
     * 宽的样张上 25→25、30→30 一个像素没动）。现在按"长条 + 贴页边 = 阴影"把它从
     * 保护里摘出来再抬回白，要求：暗带里的纸到 250 以上，暗带里的字仍是黑的，
     * 右边的正文和照片一个像素都不受影响。
     */
    private static boolean checkPrintShadow() throws IOException {
        GrayImage page = syntheticPage(6, 26, true);
        // 书脊侧 370px 宽的暗带，越靠页边越暗（0.42~0.67 倍）——真实装订阴影的典型形状
        for (int y = 0; y < H; y++) {
            int row = y * W;
            for (int x = 150; x < 520; x++) {
                double k = 0.42 + 0.25 * (x - 150) / 370.0;
                page.data[row + x] = (byte) GrayImage.clamp(
                        (int) Math.round((page.data[row + x] & 0xFF) * k));
            }
        }
        ImageIO.write(page.toBufferedImage(), "png",
                Path.of("build/selfcheck/11_shadow_dirty.png").toFile());

        GrayImage work = new GrayImage(page.width, page.height, page.data.clone());
        Pipeline.Outcome out = Pipeline.process(work,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, true));
        ImageIO.write(out.image().toBufferedImage(), "png",
                Path.of("build/selfcheck/11_shadow_clean.png").toFile());

        // 暗带内的纸（取 y=100~140 这条空白行，避开标题）：处理前 ~70，处理后应纯白
        int bandPaperBefore = regionMax(page, 160, 60, 500, 150);
        int bandPaperAfter = regionMin(out.image(), 160, 60, 500, 150);
        // 暗带内的正文：字必须还是黑的（纸刷白不能把字一起抬没）
        int bandInk = regionMin(out.image(), 160, 300, 500, 1300);
        // 暗带右边那段正文：纸同样要到纯白（暗带处理不该在页面上留分界）
        int rightPaper = regionMin(out.image(), 700, 60, 1200, 150);
        double photoDiff = regionMeanDiff(page, out.image(), 1450, 2700, 2050, 3050);
        boolean pass = out.cleaned() && bandPaperAfter >= 250 && bandInk <= 20
                && rightPaper == 255 && photoDiff <= 8;
        System.out.printf("%-14s : 带内纸 %d->%d  带内字 %d  带右纸 %d  照片改动 %.1f -> %s%n",
                "印刷还原(阴影)", bandPaperBefore, bandPaperAfter, bandInk, rightPaper, photoDiff,
                pass ? "PASS" : "FAIL");
        return pass;
    }

    /**
     * 暗带里的保护矩形不能一律摘掉：阴影雾是平的，插图有起伏。
     * 这里直接构造一个掩膜（一平一花两个矩形都在暗带内），看摘掉的是不是只有平的。
     */
    private static boolean checkStripBands() {
        int side = 2000;
        GrayImage img = new GrayImage(side, side, new byte[side * side]);
        java.util.Arrays.fill(img.data, (byte) 240);
        // 左侧暗带：整页高、600 宽，贴左边
        ShadowLifter.Band band = new ShadowLifter.Band(0, 0, 600, side);
        // 雾：一片平的灰
        for (int y = 100; y < 300; y++) {
            for (int x = 100; x < 500; x++) img.data[y * side + x] = (byte) 120;
        }
        // 内容：同样偏暗，但有黑白条纹（起伏 200）
        for (int y = 600; y < 800; y++) {
            for (int x = 100; x < 500; x++) img.data[y * side + x] = (byte) ((x / 8) % 2 == 0 ? 30 : 220);
        }

        int cols = (side + PaperWhitener.TILE - 1) / PaperWhitener.TILE;
        int rows = cols;
        boolean[] photo = new boolean[cols * rows];
        for (int ty = 3; ty <= 9; ty++) for (int tx = 3; tx <= 15; tx++) photo[ty * cols + tx] = true;
        for (int ty = 18; ty <= 24; ty++) for (int tx = 3; tx <= 15; tx++) photo[ty * cols + tx] = true;
        int[] rects = {100, 100, 500, 300, 100, 600, 500, 800};
        PaperWhitener.Mask mask = new PaperWhitener.Mask(cols, rows, photo, rects, 2, 13 * 7 + 13 * 7, 0);

        PaperWhitener.Mask out = ShadowLifter.stripBands(img, mask, new ShadowLifter.Band[]{band});
        boolean fogDropped = out.rectCount == 1;
        boolean contentKept = out.rectCount == 1 && out.rects[1] == 600;
        boolean fogTileFreed = !out.photo[6 * cols + 8];
        boolean contentTileHeld = out.photo[21 * cols + 8];
        boolean pass = fogDropped && contentKept && fogTileFreed && contentTileHeld;
        System.out.printf("%-14s : 雾状矩形摘除=%s  内容矩形保留=%s  图块位=%s/%s -> %s%n",
                "阴影带掩膜", fogDropped, contentKept, fogTileFreed, contentTileHeld,
                pass ? "PASS" : "FAIL");
        return pass;
    }

    /**
     * 扫描仪黑边：四边各贴一条纯黑细带，print 档要把它们清成纯白，
     * 同时不能碰纸、字和照片。出血图那一页在 checkPrintRestore 里已经断言零改动，
     * 正好是这条路径的反例。
     */
    private static boolean checkPrintBorder() throws IOException {
        GrayImage page = syntheticPage(6, 26, true);
        int[] edge = {8, 6, 12, 5};
        for (int y = 0; y < H; y++) {
            int row = y * W;
            for (int x = 0; x < W; x++) {
                if (x < edge[0] || x >= W - edge[1] || y < edge[2] || y >= H - edge[3]) {
                    page.data[row + x] = (byte) 28;
                }
            }
        }
        ImageIO.write(page.toBufferedImage(), "png",
                Path.of("build/selfcheck/12_border_dirty.png").toFile());

        GrayImage work = new GrayImage(page.width, page.height, page.data.clone());
        Pipeline.Outcome out = Pipeline.process(work,
                new Pipeline.Options(false, 10, false, true, false, 0, "auto", false, true));
        ImageIO.write(out.image().toBufferedImage(), "png",
                Path.of("build/selfcheck/12_border_clean.png").toFile());

        int left = regionMin(out.image(), 0, 0, edge[0], H);
        int right = regionMin(out.image(), W - edge[1], 0, W, H);
        int top = regionMin(out.image(), 0, 0, W, edge[2]);
        int bottom = regionMin(out.image(), 0, H - edge[3], W, H);
        // 黑边内侧那一圈必须也是纯白：填白之后才求纸底场的话，白色会把纸底带高，
        // 沿四边留一圈约 190px 宽的淡灰框（实测 187~250），比黑边还像扫描件。
        int innerTop = regionMin(out.image(), 1400, edge[2], 2400, 600);
        double photoDiff = regionMeanDiff(page, out.image(), 1450, 2700, 2050, 3050);
        boolean pass = out.cleaned() && left >= 250 && right >= 250 && top >= 250 && bottom >= 250
                && innerTop == 255 && photoDiff <= 8;
        System.out.printf("%-14s : 左%d 右%d 上%d 下%d 内侧%d  照片改动 %.1f -> %s%n",
                "印刷还原(黑边)", left, right, top, bottom, innerTop, photoDiff,
                pass ? "PASS" : "FAIL");
        return pass;
    }

    /**
     * 命令行路径容错：Windows 会把它认不出的字符（日文「・」这类）变成 {@code ?}，
     * 后面的目录段和文件名都得靠"唯一匹配"捞回来。这里造一棵真实的目录树来试。
     */
    private static boolean checkPathRepair() throws IOException {
        Path root = Path.of("build/selfcheck/pathrepair");
        if (Files.exists(root)) {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        Path deep = Files.createDirectories(root.resolve("人体の全解剖図鑑").resolve("第01巻"));
        Files.writeString(deep.resolve("a・b.txt"), "x");
        // 另一个目录里放两个只差一个字符的兄弟文件，用来验证"多个匹配就不猜"
        Path twin = Files.createDirectories(root.resolve("人体の全解剖図鑑").resolve("第02巻"));
        Files.writeString(twin.resolve("a・c.txt"), "x");
        Files.writeString(twin.resolve("a×c.txt"), "y");

        Path hit = PathRepair.repair("build/selfcheck/pathrepair/人体?全解剖図鑑/第01巻/a?b.txt");
        Path ambiguous = PathRepair.repair("build/selfcheck/pathrepair/人体?全解剖図鑑/第02巻/a?c.txt");
        Path none = PathRepair.repair("build/selfcheck/pathrepair/zzz?x/第01巻/a?b.txt");
        boolean pass = hit != null && hit.equals(deep.resolve("a・b.txt"))
                && ambiguous == null && none == null;
        System.out.printf("%-14s : 唯一匹配=%s  多个同名不猜=%s  无匹配=%s -> %s%n",
                "路径容错", hit != null, ambiguous == null, none == null, pass ? "PASS" : "FAIL");
        return pass;
    }

    /** 区域内小于（或大于等于）阈值的像素个数，用于数墨量。 */
    private static long regionCount(GrayImage img, int x0, int y0, int x1, int y1, int t, boolean below) {
        long n = 0;
        for (int y = Math.max(0, y0); y < Math.min(img.height, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(img.width, x1); x++) {
                int v = img.data[y * img.width + x] & 0xFF;
                if (below ? v < t : v >= t) n++;
            }
        }
        return n;
    }

    private static int regionMin(GrayImage img, int x0, int y0, int x1, int y1) {
        int min = 255;
        for (int y = Math.max(0, y0); y < Math.min(img.height, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(img.width, x1); x++) {
                int v = img.data[y * img.width + x] & 0xFF;
                if (v < min) min = v;
            }
        }
        return min;
    }

    private static int regionMax(GrayImage img, int x0, int y0, int x1, int y1) {
        int max = 0;
        for (int y = Math.max(0, y0); y < Math.min(img.height, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(img.width, x1); x++) {
                int v = img.data[y * img.width + x] & 0xFF;
                if (v > max) max = v;
            }
        }
        return max;
    }

    private static double regionMean(GrayImage img, int x0, int y0, int x1, int y1) {
        long sum = 0;
        int n = 0;
        for (int y = Math.max(0, y0); y < Math.min(img.height, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(img.width, x1); x++) {
                sum += img.data[y * img.width + x] & 0xFF;
                n++;
            }
        }
        return n == 0 ? 0 : (double) sum / n;
    }

    private static double regionMeanDiff(GrayImage a, GrayImage b, int x0, int y0, int x1, int y1) {
        long sum = 0;
        int n = 0;
        for (int y = Math.max(0, y0); y < Math.min(b.height, y1); y++) {
            for (int x = Math.max(0, x0); x < Math.min(b.width, x1); x++) {
                sum += Math.abs((a.data[y * a.width + x] & 0xFF) - (b.data[y * b.width + x] & 0xFF));
                n++;
            }
        }
        return n == 0 ? 0 : (double) sum / n;
    }
}
