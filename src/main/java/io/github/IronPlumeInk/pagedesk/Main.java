package io.github.IronPlumeInk.pagedesk;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 命令行入口。
 * 用法示例：java -jar pagedesk.jar -i book.pdf -o out --dpi 300
 */
@Command(name = "pagedesk",
        version = "PageDesk 1.14.0",
        mixinStandardHelpOptions = true,
        subcommands = MapCommand.class,
        description = "扫描页扶正：PDF/图片/多页 TIFF/CBZ/CBR/CB7 -> 纠斜、压平底色、保留版面的灰度页图，并输出坐标映射。")
public class Main implements Callable<Integer> {

    @Option(names = {"-i", "--input"},
            description = "PDF / 图片 / 多页 TIFF / WebP / CBZ / CBR / CB7，或包含它们的目录",
            converter = PathRepair.class)
    Path input;

    @Option(names = {"-o", "--output"}, description = "输出目录（默认 ./out）")
    Path output = Path.of("out");

    @Option(names = "--dpi", description = "PDF 渲染分辨率，OCR 建议 300（默认 ${DEFAULT-VALUE}）")
    int dpi = 300;

    @Option(names = "--max-angle", description = "纠斜搜索范围 ±度（默认 ${DEFAULT-VALUE}）")
    double maxAngle = 10.0;

    @Option(names = "--profile", description = "layout=保版面供 OCR（默认）/ scan=出干净图 / print=印刷还原（纸底纯白，看着像原生文档）")
    String profile = "layout";

    @Option(names = "--no-deskew", description = "关闭自动纠斜")
    boolean noDeskew;

    @Option(names = "--crop", negatable = true,
            description = "自动裁白边。layout 档默认关（裁掉页眉页脚与页码会丢版面），scan 档默认开")
    Boolean crop;

    @Option(names = "--no-clean", description = "关闭底色压平")
    boolean noClean;

    @Option(names = "--perspective", negatable = true,
            description = "页面四边检测 + 透视校正（手机拍照页的梯形/斜拍；平板扫描页会自动跳过）")
    boolean perspective;

    @Option(names = "--despeckle", description = "3x3 中值去斑点（会吃掉标点与细笔画，对 OCR 慎用）")
    boolean despeckle;

    @Option(names = "--sharpen", description = "USM 锐化强度 0~1.5。layout 档默认 0，scan 档默认 0.5")
    Double sharpen;

    @Option(names = "--transform", negatable = true,
            description = "写 transform.jsonl（每页角度与画布尺寸，用于把 OCR 坐标映射回原页）")
    Boolean transform;

    @Option(names = "--preset", description = "处理强度：auto / text / photo（默认 ${DEFAULT-VALUE}）；photo=整页按图处理，不做图文混排的白底净化")
    String preset = "auto";

    @Option(names = "--print-white", description = "print 档：归一化亮度 ≥ 此值判纸（0~255，默认 ${DEFAULT-VALUE}）。调高能留住很淡的墨，代价是纸不那么纯白")
    int printWhite = PrintCleaner.DEFAULT_WHITE;

    @Option(names = "--print-black", description = "print 档：归一化亮度 ≤ 此值判墨（0~255，默认 ${DEFAULT-VALUE}）。调低笔画更细更淡")
    int printBlack = PrintCleaner.DEFAULT_BLACK;

    @Option(names = {"-f", "--format"}, description = "输出格式：png / jpg（默认 ${DEFAULT-VALUE}）")
    String format = "png";

    @Option(names = {"-q", "--quality"}, description = "JPEG 质量 0.1~1.0（默认 ${DEFAULT-VALUE}）")
    float quality = 0.9f;

    @Option(names = "--first-page", description = "起始页，从 1 开始（默认 1）")
    int firstPage = 1;

    @Option(names = "--last-page", description = "结束页，0 表示到末页（默认 0）")
    int lastPage = 0;

    @Option(names = "--rotate", description = "整册预旋转角度（顺时针为正，用于横向扫描）")
    double preRotate = 0;

    @Option(names = "--threads", description = "并行处理的页数（默认 ${DEFAULT-VALUE}，多核可设 4~8）")
    int threads = 1;

    @Option(names = "--password", description = "加密 PDF 的密码")
    String password;

    @Option(names = "--skip-existing", description = "输出文件已存在则跳过（断点续跑）")
    boolean skipExisting;

    @Option(names = "--skip-blank", description = "不输出空白页（墨迹占比低于千分之四）")
    boolean skipBlank;

    @Option(names = "--no-exif", description = "不按 EXIF Orientation 纠正照片方向")
    boolean noExif;

    @Option(names = "--split-spread",
            description = "双页摊开扫描自动拆分：auto（默认，检测到装订线才切）/ off / lr（左半在前）/ rl（右半在前，日漫）")
    String splitSpread = "auto";

    @Option(names = "--to-pdf", arity = "0..1", fallbackValue = "auto",
            description = "把结果页图打包回 PDF（auto=输出目录下的同名 pdf），页尺寸沿用原页物理尺寸")
    String toPdf;

    @Option(names = "--pdf-lossless", description = "PDF 内嵌无损 Flate 图（默认 JPEG，体积小得多）")
    boolean pdfLossless;

    @Option(names = "--metrics", description = "在输出目录写 metrics.csv")
    boolean metrics;

    @Option(names = "--dump-original", description = "另存一份未处理的原始页图，便于对比")
    boolean dumpOriginal;

    @Option(names = {"-r", "--recursive"}, description = "输入是目录时，连子目录一起扫")
    boolean recursive;

    @Option(names = "--layout",
            description = "导出版面结构 layout.jsonl：栏位、行、段落、缩进、页眉页脚、图块（帮下游拼接 OCR）")
    boolean layoutOut;

    @Option(names = "--layout-overlay",
            description = "另存一张 <页名>_layout.png：把栏/行/段落/图块框画在页图上，肉眼看判定准不准")
    boolean layoutOverlay;

    @Option(names = "--reading-order", description = "多栏阅读顺序：ltr（默认）/ rtl（竖排、部分日漫）")
    String readingOrder = "ltr";

    @Option(names = "--no-text-layer",
            description = "不导出 PDF 自带文字层（默认把原生 PDF 的文字与逐行外框写成 text.jsonl）")
    boolean noTextLayer;

    @Option(names = "--quiet", description = "只输出错误")
    boolean quiet;

    private Pipeline.Options options;
    private boolean writeMetrics;
    private boolean wantTransform;
    private Path metricsFile;
    private Path transformFile;
    private Path textFile;
    private int textLines;
    private boolean wantLayout;
    private boolean rtlOrder;
    private Path layoutFile;
    private int layoutPages;
    private int multiColPages;
    private int pagesDone;
    private int pagesFailed;
    private int pagesSkipped;
    private int imagesOut;
    private boolean splitEnabled;
    private boolean spreadReverse;
    private PdfPackager packager;
    private Path pdfTarget;
    private final List<String> failedPages = new ArrayList<>();
    private final List<String> flaggedPages = new ArrayList<>();

    public static void main(String[] args) {
        int code = new CommandLine(new Main()).execute(args);
        System.exit(code);
    }

    @Override
    public Integer call() {
        try {
            return run();
        } catch (Exception e) {
            System.err.println("失败: " + e.getMessage());
            if (!quiet) e.printStackTrace(System.err);
            return 2;
        }
    }

    private Integer run() throws IOException {
        if (input == null) {
            System.err.println("缺少 -i/--input（PDF、图片或目录）");
            return 2;
        }
        if (!Files.exists(input)) {
            System.err.println("输入不存在: " + input);
            return 2;
        }
        if (!"auto".equals(preset) && !"text".equals(preset) && !"photo".equals(preset)) {
            System.err.println("--preset 只接受 auto/text/photo");
            return 2;
        }
        if (!"layout".equalsIgnoreCase(profile) && !"scan".equalsIgnoreCase(profile)
                && !"print".equalsIgnoreCase(profile)) {
            System.err.println("--profile 只接受 layout/scan/print");
            return 2;
        }
        if (printWhite < 20 || printWhite > 255 || printBlack < 0 || printBlack > printWhite - 20) {
            System.err.println("--print-white/--print-black 需满足 20 ≤ 白点 ≤ 255、0 ≤ 黑点 ≤ 白点-20: "
                    + printWhite + "/" + printBlack);
            return 2;
        }
        if (!"png".equalsIgnoreCase(format) && !"jpg".equalsIgnoreCase(format)
                && !"jpeg".equalsIgnoreCase(format)) {
            System.err.println("--format 只接受 png/jpg/jpeg");
            return 2;
        }
        if (dpi < 50 || dpi > 1200) {
            System.err.println("--dpi 超出合理范围 50~1200: " + dpi);
            return 2;
        }
        if (quality < 0.1f || quality > 1.0f) {
            System.err.println("--quality 需在 0.1~1.0: " + quality);
            return 2;
        }
        if (maxAngle < 0.5 || maxAngle > 45) {
            System.err.println("--max-angle 需在 0.5~45: " + maxAngle);
            return 2;
        }
        if (threads < 1 || threads > 64) {
            System.err.println("--threads 需在 1~64: " + threads);
            return 2;
        }
        if (firstPage < 1 || (lastPage > 0 && lastPage < firstPage)) {
            System.err.println("页码范围非法: " + firstPage + ".." + lastPage);
            return 2;
        }
        String splitMode = splitSpread.toLowerCase(Locale.ROOT);
        if (!List.of("auto", "off", "lr", "rl").contains(splitMode)) {
            System.err.println("--split-spread 只接受 auto/off/lr/rl");
            return 2;
        }
        String orderMode = readingOrder.toLowerCase(Locale.ROOT);
        if (!List.of("ltr", "rtl").contains(orderMode)) {
            System.err.println("--reading-order 只接受 ltr/rtl");
            return 2;
        }
        Files.createDirectories(output);
        splitEnabled = !"off".equals(splitMode);
        spreadReverse = "rl".equals(splitMode);
        wantLayout = layoutOut || layoutOverlay;
        rtlOrder = "rtl".equals(orderMode);

        // print 与 layout 一样不裁边、不锐化：还原的目标是"像原生文档"，
        // 裁边会连页边距一起切走，锐化会在纯白/纯黑交界处留下光晕。
        boolean printMode = "print".equalsIgnoreCase(profile);
        boolean layoutMode = !printMode && !"scan".equalsIgnoreCase(profile);
        boolean doCrop = crop != null ? crop : (!layoutMode && !printMode);
        double sharpenAmount = sharpen != null ? sharpen : (layoutMode || printMode ? 0.0 : 0.5);
        wantTransform = transform != null ? transform : (layoutMode || printMode);
        writeMetrics = metrics;
        options = new Pipeline.Options(!noDeskew, maxAngle, doCrop, !noClean, despeckle,
                sharpenAmount, preset, perspective, printMode, printWhite, printBlack);

        metricsFile = output.resolve("metrics.csv");
        if (writeMetrics && !Files.exists(metricsFile)) {
            Files.writeString(metricsFile, "page,sub,file,width,height,angle_deg,confidence,rotated,"
                    + "crop_x,crop_y,crop_w,crop_h,ink_ratio,photo_ratio,preset,elapsed_ms,file_out\n",
                    StandardCharsets.UTF_8);
        }
        transformFile = output.resolve("transform.jsonl");
        if (wantTransform) {
            Files.writeString(transformFile, "", StandardCharsets.UTF_8);
        }
        textFile = output.resolve("text.jsonl");
        if (!noTextLayer) {
            Files.writeString(textFile, "", StandardCharsets.UTF_8);
        }
        layoutFile = output.resolve("layout.jsonl");
        if (wantLayout) {
            Files.writeString(layoutFile, "", StandardCharsets.UTF_8);
        }
        if (toPdf != null) {
            pdfTarget = "auto".equalsIgnoreCase(toPdf)
                    ? output.resolve(stem(input) + ".pdf")
                    : Path.of(toPdf);
            packager = new PdfPackager(pdfLossless, quality);
        }

        long started = System.currentTimeMillis();
        int workers = Math.max(1, threads);
        ExecutorService pool = workers > 1 ? Executors.newFixedThreadPool(workers) : null;

        try {
            Sources src = new Sources(new Sources.Opts(recursive, firstPage, lastPage,
                    password, noExif, dpi, !noTextLayer));
            List<Sources.Item> batch = new ArrayList<>();
            int emitted = src.scan(input, item -> {
                batch.add(item);
                if (batch.size() >= workers) drain(batch, pool);
            });
            drain(batch, pool);
            for (String w : src.warnings()) {
                pagesFailed++;
                failedPages.add(w);
            }
            if (emitted == 0) {
                System.err.println("没有产出任何页: " + input);
                return 2;
            }
        } catch (IOException e) {
            System.err.println("失败: " + e.getMessage());
            return 2;
        } finally {
            if (pool != null) pool.shutdownNow();
        }

        if (packager != null) {
            try {
                packager.save(pdfTarget);
                if (!quiet) System.out.printf("PDF 已写出 %d 页: %s%n",
                        packager.pageCount(), pdfTarget.toAbsolutePath());
            } catch (IOException e) {
                pagesFailed++;
                failedPages.add("PDF 写出失败 — " + e.getMessage());
                System.err.println("PDF 写出失败: " + e.getMessage());
            } finally {
                try {
                    packager.close();
                } catch (IOException ignored) {
                    // 已经保存过，关闭失败不影响结果
                }
            }
        }

        long elapsed = System.currentTimeMillis() - started;
        if (!quiet) {
            System.out.printf("完成 %d 页（%d 张图），失败 %d 页，跳过 %d 页，用时 %.1f s，输出: %s%n",
                    pagesDone, imagesOut, pagesFailed, pagesSkipped, elapsed / 1000.0,
                    output.toAbsolutePath());
            if (textLines > 0) {
                System.out.printf("文字层 %d 行 -> %s%n", textLines,
                        textFile.getFileName());
            }
            if (wantLayout) {
                System.out.printf("版面结构 %d 页（其中 %d 页多栏）-> %s%n",
                        layoutPages, multiColPages, layoutFile.getFileName());
            }
            if (!flaggedPages.isEmpty()) {
                System.out.printf("%n需要复核的页（%d）：%n", flaggedPages.size());
                for (String s : flaggedPages) System.out.println("  " + s);
            }
            if (!failedPages.isEmpty()) {
                System.out.printf("%n失败的页（%d）：%n", failedPages.size());
                for (String s : failedPages) System.out.println("  " + s);
            }
        }
        return pagesFailed == 0 ? 0 : 1;
    }

    /** 一批页并行处理，再按页序记账，保证 metrics 与 transform 顺序与页序一致。 */
    private void drain(List<Sources.Item> batch, ExecutorService pool) {
        if (batch.isEmpty()) return;
        if (pool == null) {
            for (Sources.Item job : batch) emit(processPage(job));
        } else {
            List<Future<PageResult>> futures = new ArrayList<>(batch.size());
            for (Sources.Item job : batch) futures.add(pool.submit(() -> processPage(job)));
            for (Future<PageResult> f : futures) {
                try {
                    emit(f.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pagesFailed++;
                } catch (ExecutionException e) {
                    pagesFailed++;
                    if (!quiet) System.err.println("处理失败: " + e.getCause());
                }
            }
        }
        batch.clear();
    }

    /**
     * 一页的输出图。双页拆分时同一页会产出两个 Piece（sub=1/2），
     * subX 是它在纠斜后画布上的横坐标——transform 靠它把坐标换回原页。
     * image 只在要装回 PDF 时保留，否则写完就丢，避免并行批次里堆着整页图。
     */
    private record Piece(GrayImage image, int w, int h, String fileOut, int sub, int subX,
                         int cropX, int cropY, int cropW, int cropH,
                         int contentX, int contentY, int contentW, int contentH,
                         float pageW, float pageH, LayoutAnalyzer.Result layout) {
    }

    private record PageResult(boolean ok, boolean skipped, String skipReason, String error,
                              String name, String baseName, int pageNo, int dpi, int exif,
                              int rawW, int rawH, int preW, int preH, int deskW, int deskH,
                              int fill, double angle, double confidence, boolean rotated,
                              double ink, double photo, String presetUsed, long ms,
                              double blur, int splitAt, String note, List<Piece> pieces,
                              List<PdfText.Line> lines, QuadDetector.Quad quad) {
    }

    private PageResult processPage(Sources.Item job) {
        String name = String.format("%s_p%04d", job.baseName(), job.pageNo());
        String ext = format.equalsIgnoreCase("jpeg") ? "jpg" : format;
        long t0 = System.currentTimeMillis();
        int effDpi = job.dpi() > 0 ? job.dpi() : 300; // 图片输入没有 DPI，按 300 折算点坐标
        try {
            if (skipExisting && (Files.exists(output.resolve(name + "." + ext))
                    || Files.exists(output.resolve(name + "_1." + ext)))) {
                return skipped(job, name, t0, "已存在");
            }
            GrayImage raw = job.image();
            int rawW = raw.width;
            int rawH = raw.height;
            GrayImage pre = Math.abs(preRotate) > 0.01
                    ? Rotator.rotate(raw, preRotate, Rotator.borderLevel(raw))
                    : raw;
            int preW = pre.width;
            int preH = pre.height;
            if (dumpOriginal) {
                OutputWriter.write(pre, output.resolve(name + "_raw.png"), "png", 1f);
            }
            Pipeline.Outcome o = Pipeline.process(pre, options);
            // 原生文字层页：字是矢量的，倾斜与"空白"判断都不适用，别拿它们误伤
            boolean nativeText = !job.lines().isEmpty();
            if (!nativeText && skipBlank
                    && o.stats().inkRatio() < 0.004 && o.stats().photoRatio() <= 0.03) {
                return skipped(job, name, t0, "空白页");
            }
            GrayImage base = o.image();
            double blur = QualityCheck.laplacianVariance(base);
            String note = o.note() == null ? "" : o.note();
            if (blur < QualityCheck.BLUR_THRESHOLD) {
                note = (note + " 可能失焦(清晰度 " + String.format(Locale.ROOT, "%.0f", blur) + ")").trim();
            }
            if (nativeText) {
                note = note.contains("含照片") || note.contains("可能失焦")
                        ? "已有文字层，" + note : "已有文字层";
            }

            int baseCropX = o.cropped() && o.box() != null ? o.box().x() : -1;
            int baseCropY = o.cropped() && o.box() != null ? o.box().y() : -1;

            List<Piece> pieces = new ArrayList<>(2);
            int splitAt = -1;
            if (splitEnabled) {
                SpreadSplitter.Result sp = SpreadSplitter.detect(base);
                if (sp.split()) {
                    splitAt = sp.leftEnd();
                    int leftEnd = sp.leftEnd();
                    int rightStart = sp.rightStart();
                    for (int sub = 1; sub <= 2; sub++) {
                        boolean right = spreadReverse ? sub == 1 : sub == 2;
                        int subX = right ? rightStart : 0;
                        int w = right ? base.width - rightStart : leftEnd;
                        pieces.add(buildPiece(base, subX, w, base.height, sub, true, name, ext,
                                baseCropX, baseCropY, o.cropped(), job.pageW(), job.pageH(), effDpi));
                    }
                } else if (base.width > base.height && sp.reason() != null) {
                    // 页面是横向但没敢切：记一笔，人工看一眼是不是漏切的双页
                    note = (note + " 疑似双页未切(" + sp.reason() + ")").trim();
                }
            }
            if (pieces.isEmpty()) {
                pieces.add(buildPiece(base, 0, base.width, base.height, 1, false, name, ext,
                        baseCropX, baseCropY, o.cropped(), job.pageW(), job.pageH(), effDpi));
            }
            return new PageResult(true, false, null, null, name, job.baseName(), job.pageNo(),
                    effDpi, job.exif(), rawW, rawH, preW, preH,
                    o.deskWidth(), o.deskHeight(), o.fillLevel(),
                    o.angle(), o.confidence(), o.rotated(),
                    o.stats().inkRatio(), o.stats().photoRatio(), o.presetUsed(),
                    System.currentTimeMillis() - t0, blur, splitAt, note, pieces,
                    job.lines(), o.quad());
        } catch (IOException | RuntimeException e) {
            return new PageResult(false, false, null, e.getMessage(), name, job.baseName(),
                    job.pageNo(), effDpi, job.exif(), 0, 0, 0, 0, 0, 0, 0,
                    0, 0, false, 0, 0, null, System.currentTimeMillis() - t0, 0, -1, null,
                    List.of(), List.of(), null);
        }
    }

    /** 写出一个 Piece：切图、算版心、落盘，并算出该片在 PDF 里应有的物理尺寸。 */
    private Piece buildPiece(GrayImage base, int subX, int w, int h, int sub, boolean split,
                             String name, String ext, int baseCropX, int baseCropY,
                             boolean baseCropped, float pageW, float pageH, int dpi)
            throws IOException {
        GrayImage img = (subX == 0 && w == base.width && h == base.height)
                ? base
                : BorderCropper.crop(base, new BorderCropper.Box(subX, 0, w, h));
        BorderCropper.Box box = BorderCropper.contentBox(img, 0.015);
        int contentX = box == null ? -1 : box.x();
        int contentY = box == null ? -1 : box.y();
        int contentW = box == null ? -1 : box.w();
        int contentH = box == null ? -1 : box.h();

        int cropX;
        int cropY;
        int cropW;
        int cropH;
        if (split) {
            // 拆分后的片是"纠斜后画布"的一块，crop 原点要把这一片的横坐标算进去
            cropX = (baseCropped ? baseCropX : 0) + subX;
            cropY = baseCropped ? baseCropY : 0;
            cropW = w;
            cropH = h;
        } else if (baseCropped) {
            cropX = baseCropX;
            cropY = baseCropY;
            cropW = w;
            cropH = h;
        } else {
            cropX = -1;
            cropY = -1;
            cropW = -1;
            cropH = -1;
        }

        float pwPt = (baseCropped || pageW <= 0)
                ? (float) (w * 72.0 / dpi)
                : pageW * (w / (float) base.width);
        float phPt = (baseCropped || pageH <= 0)
                ? (float) (h * 72.0 / dpi)
                : pageH;

        String fileName = split ? name + "_" + sub + "." + ext : name + "." + ext;
        OutputWriter.write(img, output.resolve(fileName), format, quality);
        LayoutAnalyzer.Result layout = wantLayout
                ? LayoutAnalyzer.analyze(img, box, rtlOrder) : null;
        if (layoutOverlay && layout != null) {
            int dot = fileName.lastIndexOf('.');
            String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
            LayoutOverlay.write(img, layout, output.resolve(stem + "_layout.png"), rtlOrder);
        }
        return new Piece(packager != null ? img : null, w, h, fileName, sub, subX,
                cropX, cropY, cropW, cropH, contentX, contentY, contentW, contentH, pwPt, phPt,
                layout);
    }

    private PageResult skipped(Sources.Item job, String name, long t0, String reason) {
        return new PageResult(true, true, reason, null, name, job.baseName(), job.pageNo(),
                job.dpi() > 0 ? job.dpi() : 300, job.exif(), 0, 0, 0, 0, 0, 0, 0,
                0, 0, false, 0, 0, null, System.currentTimeMillis() - t0, 0, -1, null, List.of(),
                List.of(), null);
    }

    private void emit(PageResult r) {
        if (!r.ok()) {
            pagesFailed++;
            failedPages.add(r.name() + " — " + r.error());
            System.err.println("处理失败 " + r.name() + ": " + r.error());
            return;
        }
        if (r.skipped()) {
            pagesSkipped++;
            if (!quiet) System.out.printf("%-16s 跳过（%s）%n", r.name(), r.skipReason());
            return;
        }
        pagesDone++;
        if (!noTextLayer && !r.lines().isEmpty()) {
            writeTextLayer(r);
        }
        // 只把"结果被降级"的页列出来复核：纠斜判不准、含照片所以没压平、可能失焦。
        // "角度可忽略""疑似双页"属正常判断，不进清单，否则整本书全被标一遍没有意义。
        // 原生文字层的页也不进清单：字是矢量的，本来就不需要纠斜。
        if (r.lines().isEmpty() && r.note() != null
                && (r.note().contains("置信度不足") || r.note().contains("含照片")
                || r.note().contains("可能失焦"))) {
            flaggedPages.add(r.name() + " — " + r.note());
        }

        for (Piece p : r.pieces()) {
            imagesOut++;
            if (packager != null && p.image() != null) {
                try {
                    packager.addPage(p.image(), p.pageW(), p.pageH());
                } catch (IOException e) {
                    pagesFailed++;
                    failedPages.add(r.name() + " — 装 PDF 失败: " + e.getMessage());
                }
            }
            if (writeMetrics) {
                String line = String.format(Locale.ROOT,
                        "%d,%d,%s,%d,%d,%.2f,%.1f,%s,%d,%d,%d,%d,%.4f,%.3f,%s,%d,%s%n",
                        r.pageNo(), p.sub(), r.baseName(), p.w(), p.h(),
                        r.angle(), r.confidence(), r.rotated(),
                        p.cropX(), p.cropY(), p.cropW(), p.cropH(),
                        r.ink(), r.photo(), r.presetUsed(), r.ms(), p.fileOut());
                append(metricsFile, line);
            }
            if (wantTransform) {
                String line = String.format(Locale.ROOT,
                        "{\"page\":%d,\"sub\":%d,\"file\":\"%s\",\"out\":\"%s\","
                                + "\"raw_w\":%d,\"raw_h\":%d,\"exif\":%d,"
                                + "\"pre_rotate\":%.2f,\"pre_w\":%d,\"pre_h\":%d,"
                                + "\"angle_deg\":%.2f,\"rotated\":%s,\"desk_w\":%d,\"desk_h\":%d,"
                                + "\"dst_w\":%d,\"dst_h\":%d,\"fill\":%d,\"dpi\":%d,\"blur\":%.1f,"
                                + "\"crop_x\":%d,\"crop_y\":%d,\"crop_w\":%d,\"crop_h\":%d,"
                                + "\"content_x\":%d,\"content_y\":%d,\"content_w\":%d,\"content_h\":%d,"
                                + "\"quad\":%s}%n",
                        r.pageNo(), p.sub(), r.baseName(), p.fileOut(),
                        r.rawW(), r.rawH(), r.exif(), preRotate, r.preW(), r.preH(),
                        r.rotated() ? r.angle() : 0.0, r.rotated(), r.deskW(), r.deskH(),
                        p.w(), p.h(),
                        r.fill(), r.dpi(), r.blur(), p.cropX(), p.cropY(), p.cropW(), p.cropH(),
                        p.contentX(), p.contentY(), p.contentW(), p.contentH(), quadJson(r.quad()));
                append(transformFile, line);
            }
            if (wantLayout && p.layout() != null) {
                writeLayout(r, p);
            }
            if (!quiet) {
                String label = r.pieces().size() > 1 ? r.name() + "_" + p.sub() : r.name();
                System.out.printf("%-18s %4dx%-4d 角=%+5.2f°(置信 %.1f) %s%s%s 墨迹=%.1f%% 预设=%s%s  %dms -> %s%n",
                        label, p.w(), p.h(), r.angle(), r.confidence(),
                        r.rotated() ? "已旋转 " : "未旋转 ",
                        r.exif() > 1 ? "EXIF=" + r.exif() + " " : "",
                        r.note() == null || r.note().isEmpty() ? "" : "[" + r.note() + "] ",
                        r.ink() * 100, r.presetUsed(),
                        p.layout() == null ? ""
                                : String.format(Locale.ROOT, " 栏=%d行=%d段=%d%s%s",
                                p.layout().columns(), textLinesOf(p.layout()),
                                p.layout().paras().size(),
                                vtextCountOf(p.layout()) > 0
                                        ? " 竖排=" + vtextCountOf(p.layout()) : "",
                                imageCountOf(p.layout()) > 0
                                        ? " 图块=" + imageCountOf(p.layout()) : ""),
                        r.ms(), p.fileOut());
            }
        }
    }

    private static String quadJson(QuadDetector.Quad q) {
        if (q == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(',');
            sb.append('[').append(String.format(Locale.ROOT, "%.1f,%.1f", q.xs()[i], q.ys()[i]))
                    .append(']');
        }
        return sb.append(']').toString();
    }

    private static int textLinesOf(LayoutAnalyzer.Result ly) {
        int n = 0;
        for (LayoutAnalyzer.Line l : ly.lines()) {
            if ("text".equals(l.kind())) n++;
        }
        return n;
    }

    private static int imageCountOf(LayoutAnalyzer.Result ly) {
        return ly.blocks().size();
    }

    /** 要交给 OCR 的行：正的文字行 + 需要转 90° 才读得通的旋转文字行。 */
    private static boolean isOcrLine(LayoutAnalyzer.Line l) {
        return "text".equals(l.kind()) || "vtext".equals(l.kind());
    }

    /** 90° 旋转的文字块（画册职员表、竖排诗行、书脊字）条数。 */
    private static int vtextCountOf(LayoutAnalyzer.Result ly) {
        int n = 0;
        for (LayoutAnalyzer.Line l : ly.lines()) {
            if ("vtext".equals(l.kind())) n++;
        }
        return n;
    }

    /**
     * 版面结构落盘：一页一片一行，行列坐标都是**输出图**的像素，和 OCR 框同一个空间。
     * col=-1 的行是整行跨栏块（页眉/页脚/表格），不参与栏内顺序。
     */
    private void writeLayout(PageResult r, Piece p) {
        LayoutAnalyzer.Result ly = p.layout();
        StringBuilder sb = new StringBuilder(256 + ly.lines().size() * 40);
        sb.append("{\"page\":\"").append(r.name());
        if (r.pieces().size() > 1) sb.append("_").append(p.sub());
        sb.append("\",\"page_no\":").append(r.pageNo())
                .append(",\"sub\":").append(p.sub())
                .append(",\"dpi\":").append(r.dpi())
                .append(",\"w\":").append(p.w()).append(",\"h\":").append(p.h())
                .append(",\"columns\":").append(ly.columns())
                .append(",\"multi_column\":").append(ly.multi())
                .append(",\"reading_order\":\"").append(rtlOrder ? "rtl" : "ltr").append("\"")
                .append(",\"note\":\"").append(jsonEscape(ly.note() == null ? "" : ly.note()))
                .append("\",\"cols\":[");
        for (int i = 0; i < ly.cols().size(); i++) {
            LayoutAnalyzer.Column c = ly.cols().get(i);
            if (i > 0) sb.append(',');
            LayoutAnalyzer.Box b = c.box();
            sb.append('[').append(b.x0()).append(',').append(b.y0()).append(',')
                    .append(b.x1()).append(',').append(b.y1()).append(']');
        }
        sb.append("],\"boxes\":[");
        // 正文行的阅读顺序：多栏按栏（ltr 左栏先 / rtl 右栏先），单栏按 y
        List<LayoutAnalyzer.Line> boxLines = new ArrayList<>();
        if (ly.multi()) {
            for (LayoutAnalyzer.Column c : ly.cols()) {
                for (LayoutAnalyzer.Line l : c.lines()) {
                    if (isOcrLine(l)) boxLines.add(l);
                }
            }
        } else {
            for (LayoutAnalyzer.Line l : ly.lines()) {
                if (isOcrLine(l)) boxLines.add(l);
            }
        }
        StringBuilder align = new StringBuilder("[");
        StringBuilder kinds = new StringBuilder("[");
        StringBuilder rots = new StringBuilder("[");
        for (int i = 0; i < boxLines.size(); i++) {
            LayoutAnalyzer.Line l = boxLines.get(i);
            if (i > 0) {
                sb.append(',');
                align.append(',');
                kinds.append(',');
                rots.append(',');
            }
            sb.append('[').append(l.col() < 0 ? (ly.multi() ? 0 : -1) : l.col()).append(',')
                    .append(l.x0()).append(',').append(l.y0()).append(',')
                    .append(l.x1()).append(',').append(l.y1()).append(',')
                    .append(l.indent()).append(',').append(l.cells()).append(']');
            align.append('"').append(l.align()).append('"');
            kinds.append('"').append(l.kind()).append('"');
            // rot：文字是正的给 0，需要先转 90° 才能读的给 90（下游按这个转正再 OCR）
            rots.append("vtext".equals(l.kind()) ? 90 : 0);
        }
        sb.append("],\"align\":").append(align)
                .append("],\"kind\":").append(kinds)
                .append("],\"rot\":").append(rots).append(']')
                .append(",\"paras\":[");
        for (int i = 0; i < ly.paras().size(); i++) {
            if (i > 0) sb.append(',');
            LayoutAnalyzer.Para pa = ly.paras().get(i);
            sb.append('[').append(pa.col()).append(',').append(pa.x0()).append(',')
                    .append(pa.y0()).append(',').append(pa.x1()).append(',')
                    .append(pa.y1()).append(',').append(pa.lines()).append(',')
                    .append(pa.indent()).append(']');
        }
        sb.append("],\"header\":[");
        for (int i = 0; i < ly.header().size(); i++) {
            if (i > 0) sb.append(',');
            LayoutAnalyzer.Box b = ly.header().get(i);
            sb.append('[').append(b.x0()).append(',').append(b.y0()).append(',')
                    .append(b.x1()).append(',').append(b.y1()).append(']');
        }
        sb.append("],\"footer\":[");
        for (int i = 0; i < ly.footer().size(); i++) {
            if (i > 0) sb.append(',');
            LayoutAnalyzer.Box b = ly.footer().get(i);
            sb.append('[').append(b.x0()).append(',').append(b.y0()).append(',')
                    .append(b.x1()).append(',').append(b.y1()).append(']');
        }
        sb.append("],\"blocks\":[");
        for (int i = 0; i < ly.blocks().size(); i++) {
            if (i > 0) sb.append(',');
            LayoutAnalyzer.Box b = ly.blocks().get(i);
            sb.append('[').append(b.x0()).append(',').append(b.y0()).append(',')
                    .append(b.x1()).append(',').append(b.y1()).append(']');
        }
        sb.append("],\"spans\":[");
        boolean firstSpan = true;
        for (LayoutAnalyzer.Line l : ly.lines()) {
            if (!l.span()) continue;
            if (!firstSpan) sb.append(',');
            firstSpan = false;
            sb.append('[').append(l.x0()).append(',').append(l.y0()).append(',')
                    .append(l.x1()).append(',').append(l.y1()).append(']');
        }
        sb.append("]}\n");
        append(layoutFile, sb.toString());
        layoutPages++;
        if (ly.multi()) multiColPages++;
    }

    /**
     * 原生文字层落盘：一行一条，坐标是 PDF 页面空间的点（左上原点，y 向下）。
     * 与输出图无关——所以裁边、纠斜都不会让它错位，回写 PDF 时可以直接用。
     */
    private void writeTextLayer(PageResult r) {
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (PdfText.Line ln : r.lines()) {
            sb.append(String.format(Locale.ROOT,
                    "{\"page\":\"%s\",\"page_no\":%d,\"line\":%d,"
                            + "\"x0\":%.2f,\"y0\":%.2f,\"x1\":%.2f,\"y1\":%.2f,\"text\":\"%s\"}%n",
                    r.name(), r.pageNo(), i++, ln.x0(), ln.y0(), ln.x1(), ln.y1(),
                    jsonEscape(ln.text())));
        }
        append(textFile, sb.toString());
        textLines += r.lines().size();
    }

    private static String jsonEscape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static void append(Path file, String line) {
        if (file == null) return;
        try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND)) {
            w.write(line);
        } catch (IOException e) {
            System.err.println("写 " + file.getFileName() + " 失败: " + e.getMessage());
        }
    }

    private static String stem(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private static String extension(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot >= 0 ? n.substring(dot + 1) : "";
    }
}
