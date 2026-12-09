package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 把各种输入统一拆成"页"：PDF、单图、多页 TIFF/GIF、图片目录、CBZ/ZIP 漫画包。
 *
 * 输出的每一项都是"一页灰度图 + 它的来源信息"，后面的管线不关心它从哪来。
 * 读不了的文件（HEIC、DJVU、损坏的 JPEG）不会拖垮整批：记一条警告、继续下一页，
 * 最后统一报给调用方。
 *
 * 目录和压缩包里的文件按**自然序**排序（page2 排在 page10 前面），
 * 而不是字典序——扫描件的文件名几乎都是 page1..page300，字典序会把 10 排到 2 前面。
 */
public final class Sources {

    /**
     * 一页输入。dpi=0 表示不知道（图片输入），由管线按 300 折算。
     * lines 是 PDF 原生文字层（PDF 页坐标/点），扫描件和图片页为空列表。
     */
    public record Item(GrayImage image, String baseName, int pageNo, int dpi, int exif,
                       float pageW, float pageH, List<PdfText.Line> lines) {
    }

    public interface Sink {
        void accept(Item item) throws IOException;
    }

    public record Opts(boolean recursive, int firstPage, int lastPage, String password,
                       boolean noExif, int dpi, boolean textLayer) {
    }

    private static final Set<String> IMAGE_EXT =
            Set.of("png", "jpg", "jpeg", "jpe", "jfif", "bmp", "gif", "tif", "tiff");
    private static final Set<String> ARCHIVE_EXT = Set.of("cbz", "zip");
    /** 单张图超过这个体积就跳过，防压缩炸弹。 */
    private static final long MAX_ENTRY_BYTES = 200L * 1024 * 1024;

    private final Opts opts;
    private final List<String> warnings = new ArrayList<>();

    public Sources(Opts opts) {
        this.opts = opts;
    }

    public List<String> warnings() {
        return warnings;
    }

    /** 扫描输入并逐页回调；返回产出的页数。致命问题（文件不存在、目录空）抛 IOException。 */
    public int scan(Path input, Sink sink) throws IOException {
        if (!Files.exists(input)) throw new IOException("输入不存在: " + input);
        if (Files.isDirectory(input)) return scanDirectory(input, sink);
        return scanFile(input, sink, 1);
    }

    // ---------------------------------------------------------------- 目录

    private int scanDirectory(Path dir, Sink sink) throws IOException {
        List<Path> files = new ArrayList<>();
        if (opts.recursive()) {
            try (var walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
        } else {
            try (var list = Files.list(dir)) {
                list.filter(Files::isRegularFile).forEach(files::add);
            }
        }
        files.sort(Comparator.comparing(p -> relativeName(dir, p), Sources::compareNatural));
        if (files.isEmpty()) throw new IOException("目录里没有文件: " + dir);

        int total = 0;
        int index = 0;
        for (Path f : files) {
            String ext = extension(f);
            if (!supported(ext)) {
                warnings.add(f.getFileName() + " — " + hint(ext));
                continue;
            }
            try {
                total += scanFile(f, sink, index + 1);
                index++;
            } catch (IOException | RuntimeException e) {
                // 单张坏图不能拖垮整批：记一笔，继续下一个文件
                warnings.add(f.getFileName() + " — " + e.getMessage());
            }
        }
        if (index == 0) {
            throw new IOException("目录里没有可处理的文件（支持 PDF / 图片 / CBZ / ZIP）: " + dir);
        }
        return total;
    }

    // ---------------------------------------------------------------- 单文件

    /** pageNo 对多页来源是真实页号；对单页来源用 index 当作全局序号。 */
    private int scanFile(Path file, Sink sink, int index) throws IOException {
        String ext = extension(file);
        if (ext.equals("pdf")) return scanPdf(file, sink);
        if (ARCHIVE_EXT.contains(ext)) return scanArchive(file, sink);
        if (IMAGE_EXT.contains(ext)) return scanImage(file, sink, index);
        throw new IOException(file.getFileName() + " — " + hint(ext));
    }

    /** 不支持的格式要说清楚下一步该干什么，不要只丢一个"不支持"。 */
    private static String hint(String ext) {
        String e = ext.toLowerCase(Locale.ROOT);
        switch (e) {
            case "heic", "heif", "avif":
                return "HEIC/AVIF（手机/相机原图）JVM 无法解码，请先用工具转成 JPG 或 PNG";
            case "webp":
                return "WebP 需要额外解码器，请先转成 PNG/JPG（或无损失存成 PNG）";
            case "jp2", "jpx", "j2k", "jpf":
                return "JPEG2000 需要额外解码器，请先转成 TIFF/PNG";
            case "djvu", "djv":
                return "DjVu 请先用 ddjvu/在线工具导出成 PDF 或 TIFF";
            case "cbr", "rar":
                return "CBR 是 RAR 包，Java 无内置解压；请解压成目录或改存 CBZ";
            case "epub":
                return "EPUB 是文字型容器，不是扫描页；若为图册版请解包后按图片目录处理";
            case "7z", "mobi", "azw3", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "txt", "md":
                return "这不是扫描页文件；需要版面请先导出成 PDF 再处理";
            default:
                return "不支持的格式（." + ext + "）；支持 PDF、PNG/JPG/BMP/GIF/TIFF（含多页）、CBZ/ZIP";
        }
    }

    private int scanPdf(Path file, Sink sink) throws IOException {
        PDDocument doc;
        try {
            doc = opts.password() == null
                    ? Loader.loadPDF(file.toFile())
                    : Loader.loadPDF(file.toFile(), opts.password());
        } catch (InvalidPasswordException e) {
            throw new IOException(opts.password() == null
                    ? "PDF 受密码保护，请用 --password 指定密码"
                    : "PDF 密码错误，或文件已损坏");
        }
        try (PDDocument opened = doc) {
            PDFRenderer renderer = new PDFRenderer(opened);
            int total = opened.getNumberOfPages();
            if (total == 0) throw new IOException("PDF 没有页面");
            int from = Math.max(1, opts.firstPage());
            int to = opts.lastPage() <= 0 ? total : Math.min(total, opts.lastPage());
            if (from > total) throw new IOException("起始页超过页数（共 " + total + " 页）");
            int count = 0;
            for (int p = from; p <= to; p++) {
                BufferedImage bi = renderer.renderImageWithDPI(p - 1, opts.dpi(), ImageType.GRAY);
                float[] rect = pageSizePt(opened, p);
                List<PdfText.Line> lines = opts.textLayer()
                        ? PdfText.lines(opened, p) : List.of();
                sink.accept(new Item(GrayImage.from(bi), stem(file), p, opts.dpi(), 1,
                        rect[0], rect[1], lines));
                count++;
            }
            return count;
        } catch (RuntimeException e) {
            throw new IOException("渲染失败: " + e.getMessage(), e);
        }
    }

    /** 单张图，按帧数展开（多页 TIFF、多帧 GIF）。逐帧吐出去，不把整本攒在内存里。 */
    private int scanImage(Path file, Sink sink, int index) throws IOException {
        int exif = 1;
        String ext = extension(file);
        if (!opts.noExif() && (ext.equals("jpg") || ext.equals("jpeg")
                || ext.equals("tif") || ext.equals("tiff"))) {
            exif = ExifOrientation.read(file);
        }
        String base = stem(file);
        int count = 0;
        try (ImageInputStream iis = ImageIO.createImageInputStream(file.toFile())) {
            if (iis == null) throw new IOException("无法打开文件");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IOException("没有可用的解码器（JVM 自带的 ImageIO 只支持 "
                        + "PNG/JPG/BMP/GIF/TIFF）");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false, false);
                int n;
                try {
                    n = reader.getNumImages(true);
                } catch (IOException | UnsupportedOperationException e) {
                    n = 1; // 有的解码器不支持数帧，按单帧处理
                }
                if (n <= 0) n = 1;
                for (int i = 0; i < n; i++) {
                    BufferedImage bi;
                    try {
                        bi = reader.read(i);
                    } catch (IOException | IndexOutOfBoundsException e) {
                        break; // 读到坏帧：已经出去的页保留，后面停在这
                    }
                    if (bi == null) continue;
                    GrayImage g = GrayImage.from(bi);
                    if (exif > 1) g = ExifOrientation.apply(g, exif);
                    // 单帧图沿用调用方给的序号（目录里的第 N 张），多帧图按帧号
                    sink.accept(new Item(g, base, n == 1 ? index : i + 1, 0, exif, 0f, 0f,
                            List.of()));
                    count++;
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new IOException("读取失败: " + e.getMessage(), e);
        }
        if (count == 0) throw new IOException("没有读到图像数据");
        return count;
    }

    /** CBZ/ZIP：包内图片按自然序展开成页。 */
    private int scanArchive(Path file, Sink sink) throws IOException {
        List<ZipEntry> entries = new ArrayList<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var it = zip.entries();
            while (it.hasMoreElements()) {
                ZipEntry e = it.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                String ext = extensionOf(name);
                if (!IMAGE_EXT.contains(ext)) continue;
                if (e.getSize() > MAX_ENTRY_BYTES) {
                    warnings.add(e.getName() + " — 单张过大，已跳过");
                    continue;
                }
                entries.add(e);
            }
            entries.sort(Comparator.comparing(ZipEntry::getName, Sources::compareNatural));
            if (entries.isEmpty()) throw new IOException("压缩包里没有图片");

            String base = stem(file);
            int count = 0;
            for (ZipEntry e : entries) {
                byte[] bytes;
                try (InputStream in = zip.getInputStream(e)) {
                    bytes = in.readAllBytes();
                }
                BufferedImage bi = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                if (bi == null) {
                    warnings.add(file.getFileName() + ":" + e.getName() + " — 无法解码，已跳过");
                    continue;
                }
                sink.accept(new Item(GrayImage.from(bi), base, count + 1, 0, 1, 0f, 0f,
                        List.of()));
                count++;
            }
            if (count == 0) throw new IOException("压缩包里的图片都读不出来");
            return count;
        } catch (java.util.zip.ZipException e) {
            throw new IOException("压缩包损坏或加密: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static boolean supported(String ext) {
        return ext.equals("pdf") || ARCHIVE_EXT.contains(ext) || IMAGE_EXT.contains(ext);
    }

    private static String relativeName(Path dir, Path f) {
        Path rel = dir.relativize(f);
        return rel.toString();
    }

    /** 自然序：数字段按数值比较，"p2" 排在 "p10" 前。 */
    static int compareNatural(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int si = i;
                int sj = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                String na = trimZeros(a.substring(si, i));
                String nb = trimZeros(b.substring(sj, j));
                if (na.length() != nb.length()) return Integer.compare(na.length(), nb.length());
                int c = na.compareTo(nb);
                if (c != 0) return c;
            } else {
                int c = Character.compare(Character.toLowerCase(ca), Character.toLowerCase(cb));
                if (c != 0) return c;
                i++;
                j++;
            }
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    private static String trimZeros(String s) {
        int k = 0;
        while (k < s.length() - 1 && s.charAt(k) == '0') k++;
        return s.substring(k);
    }

    private static float[] pageSizePt(PDDocument doc, int pageNo) {
        var page = doc.getPage(pageNo - 1);
        var box = page.getMediaBox();
        float w = box.getWidth();
        float h = box.getHeight();
        int rot = ((page.getRotation() % 360) + 360) % 360;
        if (rot == 90 || rot == 270) {
            float t = w;
            w = h;
            h = t;
        }
        return new float[]{w, h};
    }

    private static String stem(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private static String extension(Path p) {
        return extensionOf(p.getFileName().toString());
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1
                ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }
}
