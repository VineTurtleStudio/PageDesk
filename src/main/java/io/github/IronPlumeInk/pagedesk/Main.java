package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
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
        version = "PageDesk 1.2.0",
        mixinStandardHelpOptions = true,
        subcommands = MapCommand.class,
        description = "扫描页扶正：PDF/图片 -> 纠斜、压平底色、保留版面的灰度页图，并输出坐标映射。")
public class Main implements Callable<Integer> {

    @Option(names = {"-i", "--input"}, description = "PDF 文件、图片文件，或图片目录")
    Path input;

    @Option(names = {"-o", "--output"}, description = "输出目录（默认 ./out）")
    Path output = Path.of("out");

    @Option(names = "--dpi", description = "PDF 渲染分辨率，OCR 建议 300（默认 ${DEFAULT-VALUE}）")
    int dpi = 300;

    @Option(names = "--max-angle", description = "纠斜搜索范围 ±度（默认 ${DEFAULT-VALUE}）")
    double maxAngle = 10.0;

    @Option(names = "--profile", description = "layout=保版面供 OCR（默认）/ scan=出干净图")
    String profile = "layout";

    @Option(names = "--no-deskew", description = "关闭自动纠斜")
    boolean noDeskew;

    @Option(names = "--crop", negatable = true,
            description = "自动裁白边。layout 档默认关（裁掉页眉页脚与页码会丢版面），scan 档默认开")
    Boolean crop;

    @Option(names = "--no-clean", description = "关闭底色压平")
    boolean noClean;

    @Option(names = "--despeckle", description = "3x3 中值去斑点（会吃掉标点与细笔画，对 OCR 慎用）")
    boolean despeckle;

    @Option(names = "--sharpen", description = "USM 锐化强度 0~1.5。layout 档默认 0，scan 档默认 0.5")
    Double sharpen;

    @Option(names = "--transform", negatable = true,
            description = "写 transform.jsonl（每页角度与画布尺寸，用于把 OCR 坐标映射回原页）")
    Boolean transform;

    @Option(names = "--preset", description = "处理强度：auto / text / photo（默认 ${DEFAULT-VALUE}）")
    String preset = "auto";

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

    @Option(names = "--skip-blank", description = "不输出空白页（墨迹占比 < 0.4%）")
    boolean skipBlank;

    @Option(names = "--no-exif", description = "不按 EXIF Orientation 纠正照片方向")
    boolean noExif;

    @Option(names = "--metrics", description = "在输出目录写 metrics.csv")
    boolean metrics;

    @Option(names = "--dump-original", description = "另存一份未处理的原始页图，便于对比")
    boolean dumpOriginal;

    @Option(names = "--quiet", description = "只输出错误")
    boolean quiet;

    private static final List<String> IMAGE_EXT = List.of("png", "jpg", "jpeg", "bmp", "tif", "tiff", "gif");

    private Pipeline.Options options;
    private boolean writeMetrics;
    private boolean wantTransform;
    private Path metricsFile;
    private Path transformFile;
    private int pagesDone;
    private int pagesFailed;
    private int pagesSkipped;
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
        if (!"layout".equalsIgnoreCase(profile) && !"scan".equalsIgnoreCase(profile)) {
            System.err.println("--profile 只接受 layout/scan");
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
        Files.createDirectories(output);

        boolean layoutMode = !"scan".equalsIgnoreCase(profile);
        boolean doCrop = crop != null ? crop : !layoutMode;
        double sharpenAmount = sharpen != null ? sharpen : (layoutMode ? 0.0 : 0.5);
        wantTransform = transform != null ? transform : layoutMode;
        writeMetrics = metrics;
        options = new Pipeline.Options(!noDeskew, maxAngle, doCrop, !noClean, despeckle,
                sharpenAmount, preset);

        metricsFile = output.resolve("metrics.csv");
        if (writeMetrics && !Files.exists(metricsFile)) {
            Files.writeString(metricsFile, "page,file,width,height,angle_deg,confidence,rotated,"
                    + "crop_x,crop_y,crop_w,crop_h,ink_ratio,photo_ratio,preset,elapsed_ms,file_out\n",
                    StandardCharsets.UTF_8);
        }
        transformFile = output.resolve("transform.jsonl");
        if (wantTransform) {
            Files.writeString(transformFile, "", StandardCharsets.UTF_8);
        }

        long started = System.currentTimeMillis();
        int workers = Math.max(1, threads);
        ExecutorService pool = workers > 1 ? Executors.newFixedThreadPool(workers) : null;

        try {
            if (Files.isDirectory(input)) {
                List<Path> files = sortedImages(input);
                if (files.isEmpty()) {
                    System.err.println("目录里没有可识别的图片: " + input);
                    return 2;
                }
                List<Job> batch = new ArrayList<>();
                int index = 1;
                for (Path f : files) {
                    Loaded bitmap = readBitmap(f);
                    if (bitmap == null) {
                        pagesFailed++;
                        continue;
                    }
                    // 目录里的每张图当成一"页"，序号递增，transform.jsonl 才能按页查
                    batch.add(new Job(bitmap.img(), stem(f), index++, -1, bitmap.exif()));
                    if (batch.size() >= workers) drain(batch, pool);
                }
                drain(batch, pool);
            } else if (extension(input).equalsIgnoreCase("pdf")) {
                PDDocument doc;
                try {
                    doc = password == null
                            ? Loader.loadPDF(input.toFile())
                            : Loader.loadPDF(input.toFile(), password);
                } catch (InvalidPasswordException e) {
                    System.err.println(password == null
                            ? "PDF 受密码保护，请用 --password 指定密码"
                            : "PDF 密码错误，或文件已损坏");
                    return 2;
                }
                try (PDDocument opened = doc) {
                    PDFRenderer renderer = new PDFRenderer(opened);
                    int total = opened.getNumberOfPages();
                    int from = Math.max(1, firstPage);
                    int to = lastPage <= 0 ? total : Math.min(total, lastPage);
                    if (to > total) {
                        System.err.printf("PDF 只有 %d 页，已截到末页%n", total);
                    }
                    List<Job> batch = new ArrayList<>();
                    for (int p = from; p <= to; p++) {
                        BufferedImage bi = renderer.renderImageWithDPI(p - 1, dpi, ImageType.GRAY);
                        batch.add(new Job(GrayImage.from(bi), stem(input), p, dpi, 1));
                        if (batch.size() >= workers) drain(batch, pool);
                    }
                    drain(batch, pool);
                }
            } else {
                Loaded bitmap = readBitmap(input);
                if (bitmap == null) {
                    System.err.println("无法读取图片: " + input);
                    return 2;
                }
                List<Job> batch = new ArrayList<>();
                batch.add(new Job(bitmap.img(), stem(input), 1, -1, bitmap.exif()));
                drain(batch, pool);
            }
        } finally {
            if (pool != null) pool.shutdownNow();
        }

        long elapsed = System.currentTimeMillis() - started;
        if (!quiet) {
            System.out.printf("完成 %d 页，失败 %d 页，跳过 %d 页，用时 %.1f s，输出: %s%n",
                    pagesDone, pagesFailed, pagesSkipped, elapsed / 1000.0, output.toAbsolutePath());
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

    private List<Path> sortedImages(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> IMAGE_EXT.contains(extension(p).toLowerCase(Locale.ROOT)))
                    .sorted()
                    .forEach(files::add);
        }
        return files;
    }

    /** 一批页并行处理，再按页序记账，保证 metrics 与 transform 顺序与页序一致。 */
    private void drain(List<Job> batch, ExecutorService pool) {
        if (batch.isEmpty()) return;
        if (pool == null) {
            for (Job job : batch) emit(processPage(job));
        } else {
            List<Future<PageResult>> futures = new ArrayList<>(batch.size());
            for (Job job : batch) futures.add(pool.submit(() -> processPage(job)));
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

    private record Loaded(GrayImage img, int exif) {
    }

    /** 读一张图片并应用 EXIF 方向；读不出返回 null。 */
    private Loaded readBitmap(Path f) throws IOException {
        BufferedImage bi = ImageIO.read(f.toFile());
        if (bi == null) return null;
        int exif = 1;
        String ext = extension(f).toLowerCase(Locale.ROOT);
        if (!noExif && (ext.equals("jpg") || ext.equals("jpeg")
                || ext.equals("tif") || ext.equals("tiff"))) {
            exif = ExifOrientation.read(f);
        }
        GrayImage g = GrayImage.from(bi);
        if (exif > 1) g = ExifOrientation.apply(g, exif);
        return new Loaded(g, exif);
    }

    private record Job(GrayImage raw, String baseName, int pageNo, int dpi, int exif) {
    }

    private record PageResult(boolean ok, boolean skipped, String skipReason, String error,
                              String name, String baseName, int pageNo, int dpi, int exif,
                              int rawW, int rawH, int preW, int preH, int deskW, int deskH,
                              int dstW, int dstH, int fill, double angle, double confidence,
                              boolean rotated, BorderCropper.Box box, boolean cropped,
                              double ink, double photo, String presetUsed, long ms,
                              String fileOut, String note) {
    }

    private PageResult processPage(Job job) {
        String name = String.format("%s_p%04d", job.baseName(), job.pageNo());
        String ext = format.equalsIgnoreCase("jpeg") ? "jpg" : format;
        Path target = output.resolve(name + "." + ext);
        long t0 = System.currentTimeMillis();
        try {
            if (skipExisting && Files.exists(target)) {
                return skipped(job, name, t0, "已存在");
            }
            GrayImage raw = job.raw();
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
            if (skipBlank && o.stats().inkRatio() < 0.004 && o.stats().photoRatio() <= 0.03) {
                return skipped(job, name, t0, "空白页");
            }
            OutputWriter.write(o.image(), target, format, quality);
            return new PageResult(true, false, null, null, name, job.baseName(), job.pageNo(),
                    job.dpi(), job.exif(), rawW, rawH, preW, preH,
                    o.deskWidth(), o.deskHeight(), o.image().width, o.image().height, o.fillLevel(),
                    o.angle(), o.confidence(), o.rotated(), o.box(), o.cropped(),
                    o.stats().inkRatio(), o.stats().photoRatio(), o.presetUsed(),
                    System.currentTimeMillis() - t0, target.getFileName().toString(), o.note());
        } catch (IOException | RuntimeException e) {
            return new PageResult(false, false, null, e.getMessage(), name, job.baseName(),
                    job.pageNo(), job.dpi(), job.exif(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    false, null, false, 0, 0, null, System.currentTimeMillis() - t0, null, null);
        }
    }

    private PageResult skipped(Job job, String name, long t0, String reason) {
        return new PageResult(true, true, reason, null, name, job.baseName(), job.pageNo(),
                job.dpi(), job.exif(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, null, false,
                0, 0, null, System.currentTimeMillis() - t0, null, null);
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
        // 只把"结果被降级"的页列出来复核：纠斜判不准、含照片所以没压平。
        // "角度可忽略"属正常情况，不进清单，否则整本书全被标一遍没有意义。
        if (r.note() != null
                && (r.note().contains("置信度不足") || r.note().contains("含照片"))) {
            flaggedPages.add(r.name() + " — " + r.note());
        }
        BorderCropper.Box box = r.box();

        // 裁边时：crop 原点 = 版心原点；输出图的版心就是整幅
        int cropX = r.cropped() && box != null ? box.x() : -1;
        int cropY = r.cropped() && box != null ? box.y() : -1;
        int cropW = r.cropped() && box != null ? box.w() : -1;
        int cropH = r.cropped() && box != null ? box.h() : -1;
        int contentX = r.cropped() ? 0 : (box == null ? -1 : box.x());
        int contentY = r.cropped() ? 0 : (box == null ? -1 : box.y());
        int contentW = r.cropped() ? r.dstW() : (box == null ? -1 : box.w());
        int contentH = r.cropped() ? r.dstH() : (box == null ? -1 : box.h());

        if (writeMetrics) {
            String line = String.format(Locale.ROOT, "%d,%s,%d,%d,%.2f,%.1f,%s,%d,%d,%d,%d,%.4f,%.3f,%s,%d,%s%n",
                    r.pageNo(), r.baseName(), r.dstW(), r.dstH(),
                    r.angle(), r.confidence(), r.rotated(), cropX, cropY, cropW, cropH,
                    r.ink(), r.photo(), r.presetUsed(), r.ms(), r.fileOut());
            append(metricsFile, line);
        }
        if (wantTransform) {
            String line = String.format(Locale.ROOT,
                    "{\"page\":%d,\"file\":\"%s\",\"out\":\"%s\","
                            + "\"raw_w\":%d,\"raw_h\":%d,\"exif\":%d,"
                            + "\"pre_rotate\":%.2f,\"pre_w\":%d,\"pre_h\":%d,"
                            + "\"angle_deg\":%.2f,\"rotated\":%s,\"desk_w\":%d,\"desk_h\":%d,"
                            + "\"dst_w\":%d,\"dst_h\":%d,\"fill\":%d,\"dpi\":%d,"
                            + "\"crop_x\":%d,\"crop_y\":%d,\"crop_w\":%d,\"crop_h\":%d,"
                            + "\"content_x\":%d,\"content_y\":%d,\"content_w\":%d,\"content_h\":%d}%n",
                    r.pageNo(), r.baseName(), r.fileOut(),
                    r.rawW(), r.rawH(), r.exif(), preRotate, r.preW(), r.preH(),
                    r.rotated() ? r.angle() : 0.0, r.rotated(), r.deskW(), r.deskH(),
                    r.dstW(), r.dstH(),
                    r.fill(), r.dpi(), cropX, cropY, cropW, cropH,
                    contentX, contentY, contentW, contentH);
            append(transformFile, line);
        }
        if (!quiet) {
            System.out.printf("%-16s %4dx%-4d 角=%+5.2f°(置信 %.1f) %s%s%s 墨迹=%.1f%% 预设=%s  %dms -> %s%n",
                    r.name(), r.dstW(), r.dstH(), r.angle(), r.confidence(),
                    r.rotated() ? "已旋转 " : "未旋转 ",
                    r.exif() > 1 ? "EXIF=" + r.exif() + " " : "",
                    r.note() == null || r.note().isEmpty() ? "" : "[" + r.note() + "] ",
                    r.ink() * 100, r.presetUsed(), r.ms(), r.fileOut());
        }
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
