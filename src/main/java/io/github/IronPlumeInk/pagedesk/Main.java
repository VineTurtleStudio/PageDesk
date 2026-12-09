package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * 命令行入口。
 * 用法示例：java -jar pagedesk.jar -i book.pdf -o out --dpi 300
 */
@Command(name = "pagedesk",
        version = "PageDesk 1.0.0",
        mixinStandardHelpOptions = true,
        description = "扫描页扶正与清理：PDF/图片 -> 纠斜、裁边、压平底色、轻度锐化后的灰度页图。")
public class Main implements Callable<Integer> {

    @Option(names = {"-i", "--input"}, required = true, description = "PDF 文件、图片文件，或图片目录")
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

    @Option(names = "--metrics", description = "在输出目录写 metrics.csv")
    boolean metrics;

    @Option(names = "--dump-original", description = "另存一份未处理的原始页图，便于对比")
    boolean dumpOriginal;

    @Option(names = "--quiet", description = "只输出错误")
    boolean quiet;

    private static final List<String> IMAGE_EXT = List.of("png", "jpg", "jpeg", "bmp", "tif", "tiff", "gif");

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
        Files.createDirectories(output);

        boolean layoutMode = !"scan".equalsIgnoreCase(profile);
        boolean doCrop = crop != null ? crop : !layoutMode;
        double sharpenAmount = sharpen != null ? sharpen : (layoutMode ? 0.0 : 0.5);
        boolean writeTransform = transform != null ? transform : layoutMode;

        Pipeline.Options options = new Pipeline.Options(
                !noDeskew, maxAngle, doCrop, !noClean, despeckle, sharpenAmount, preset);

        Path metricsFile = output.resolve("metrics.csv");
        if (metrics && !Files.exists(metricsFile)) {
            Files.writeString(metricsFile, "page,file,width,height,angle_deg,confidence,rotated,"
                    + "crop_x,crop_y,crop_w,crop_h,ink_ratio,photo_ratio,preset,elapsed_ms,file_out\n",
                    StandardCharsets.UTF_8);
        }
        Path transformFile = output.resolve("transform.jsonl");
        if (writeTransform) {
            Files.writeString(transformFile, "", StandardCharsets.UTF_8);
        }

        long started = System.currentTimeMillis();
        int pagesDone = 0;
        int pagesFailed = 0;

        if (Files.isDirectory(input)) {
            List<Path> files = new ArrayList<>();
            try (var stream = Files.list(input)) {
                stream.filter(p -> IMAGE_EXT.contains(extension(p).toLowerCase(Locale.ROOT)))
                        .sorted()
                        .forEach(files::add);
            }
            if (files.isEmpty()) {
                System.err.println("目录里没有可识别的图片: " + input);
                return 2;
            }
            for (Path f : files) {
                BufferedImage bi = ImageIO.read(f.toFile());
                if (bi == null) {
                    pagesFailed++;
                    continue;
                }
                pagesDone += handleImage(GrayImage.from(bi), stem(f), 1, -1, options, metricsFile,
                        writeTransform ? transformFile : null);
            }
        } else if (extension(input).equalsIgnoreCase("pdf")) {
            try (PDDocument doc = Loader.loadPDF(input.toFile())) {
                PDFRenderer renderer = new PDFRenderer(doc);
                int total = doc.getNumberOfPages();
                int from = Math.max(1, firstPage);
                int to = lastPage <= 0 ? total : Math.min(total, lastPage);
                for (int p = from; p <= to; p++) {
                    BufferedImage bi = renderer.renderImageWithDPI(p - 1, dpi, ImageType.GRAY);
                    pagesDone += handleImage(GrayImage.from(bi), stem(input), p, dpi, options, metricsFile,
                            writeTransform ? transformFile : null);
                }
            }
        } else {
            BufferedImage bi = ImageIO.read(input.toFile());
            if (bi == null) {
                System.err.println("无法读取图片: " + input);
                return 2;
            }
            pagesDone += handleImage(GrayImage.from(bi), stem(input), 1, -1, options, metricsFile,
                    writeTransform ? transformFile : null);
        }

        long elapsed = System.currentTimeMillis() - started;
        if (!quiet) {
            System.out.printf("完成 %d 页，失败 %d 页，用时 %.1f s，输出: %s%n",
                    pagesDone, pagesFailed, elapsed / 1000.0, output.toAbsolutePath());
        }
        return pagesFailed == 0 ? 0 : 1;
    }

    /** 处理并写出一页；返回成功页数（0/1）。sourceDpi 为 -1 表示输入不是 PDF。 */
    private int handleImage(GrayImage raw, String baseName, int pageNo, int sourceDpi,
                            Pipeline.Options options, Path metricsFile, Path transformFile) {
        String name = String.format("%s_p%04d", baseName, pageNo);
        long t0 = System.currentTimeMillis();
        try {
            GrayImage pre = Math.abs(preRotate) > 0.01 ? Rotator.rotate(raw, preRotate) : raw;
            if (dumpOriginal) {
                OutputWriter.write(pre, output.resolve(name + "_raw.png"), "png", 1f);
            }
            Pipeline.Outcome outcome = Pipeline.process(pre, options);
            Path target = output.resolve(name + "." + (format.equalsIgnoreCase("jpeg") ? "jpg" : format));
            OutputWriter.write(outcome.image(), target, format, quality);

            if (metrics) {
                BorderCropper.Box box = outcome.box();
                String line = String.format(Locale.ROOT, "%d,%s,%d,%d,%.2f,%.1f,%s,%d,%d,%d,%d,%.4f,%.3f,%s,%d,%s%n",
                        pageNo, baseName, outcome.image().width, outcome.image().height,
                        outcome.angle(), outcome.confidence(), outcome.rotated(),
                        box == null ? -1 : box.x(), box == null ? -1 : box.y(),
                        box == null ? -1 : box.w(), box == null ? -1 : box.h(),
                        outcome.stats().inkRatio(), outcome.stats().photoRatio(),
                        outcome.presetUsed(), System.currentTimeMillis() - t0, target.getFileName());
                try (BufferedWriter w = Files.newBufferedWriter(metricsFile, StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.APPEND)) {
                    w.write(line);
                }
            }

            if (!quiet) {
                System.out.printf("%-14s %4dx%-4d 角=%+5.2f°(置信 %.1f) %s%s 墨迹=%.1f%% 预设=%s  %dms -> %s%n",
                        name, outcome.image().width, outcome.image().height,
                        outcome.angle(), outcome.confidence(),
                        outcome.rotated() ? "已旋转 " : "未旋转 ",
                        outcome.note().isEmpty() ? "" : "[" + outcome.note() + "] ",
                        outcome.stats().inkRatio() * 100, outcome.presetUsed(),
                        System.currentTimeMillis() - t0, target.getFileName());
            }

            if (transformFile != null) {
                BorderCropper.Box box = outcome.box();
                String line = String.format(Locale.ROOT,
                        "{\"page\":%d,\"file\":\"%s\",\"out\":\"%s\",\"src_w\":%d,\"src_h\":%d,"
                                + "\"dst_w\":%d,\"dst_h\":%d,\"angle_deg\":%.2f,\"rotated\":%s,"
                                + "\"pre_rotate\":%.2f,\"fill\":%d,\"dpi\":%d,"
                                + "\"crop_x\":%d,\"crop_y\":%d,\"crop_w\":%d,\"crop_h\":%d}%n",
                        pageNo, baseName, target.getFileName(),
                        outcome.sourceWidth(), outcome.sourceHeight(),
                        outcome.image().width, outcome.image().height,
                        outcome.angle(), outcome.rotated(), preRotate, outcome.fillLevel(),
                        sourceDpi,
                        box == null ? -1 : box.x(), box == null ? -1 : box.y(),
                        box == null ? -1 : box.w(), box == null ? -1 : box.h());
                try (BufferedWriter w = Files.newBufferedWriter(transformFile, StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.APPEND)) {
                    w.write(line);
                }
            }

            return 1;
        } catch (IOException | RuntimeException e) {
            System.err.println("处理失败 " + name + ": " + e.getMessage());
            return 0;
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
