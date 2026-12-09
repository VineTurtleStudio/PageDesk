package io.github.IronPlumeInk.pagedesk;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 造多格式输入样张：多页 TIFF、CBZ 漫画包（条目顺序故意打乱）、
 * 文件名自然序目录（page1/page2/page10）、以及一个不支持的假 .webp。
 */
public final class MakeInputs {

    public static void main(String[] args) throws IOException {
        Path root = Path.of("build", "inputs");
        Files.createDirectories(root);
        Path dirRoot = root.resolve("dir");
        if (Files.exists(dirRoot)) {
            try (var walk = Files.walk(dirRoot)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
        Files.createDirectories(dirRoot);

        writeTiff(root.resolve("multi.tif"), new double[]{1.6, -0.9, 0.0});
        // 同一帧存一份 PNG，方便肉眼对比"进 TIFF 的原始页 vs 处理后的输出"
        writePng(root.resolve("tiff_frame1.png"), 1.6);

        Path cbzDir = root.resolve("cbz");
        Files.createDirectories(cbzDir);
        // 条目按 p1 / p10 / p2 的乱序写入，靠自然序纠正
        writeCbz(root.resolve("book.cbz"), new String[]{"p10.png", "p1.png", "p2.png"});
        // 7z 同理，但 7z 只能顺序读，验证顺序路径
        write7z(root.resolve("book.cb7"), new String[]{"p01.png", "p02.png"});

        writePng(dirRoot.resolve("page10.png"), 0.4);
        writePng(dirRoot.resolve("page2.png"), -1.2);
        writePng(dirRoot.resolve("page1.png"), 1.0);

        // 双栏页：左栏 x 250..1100，右栏 1330..2230，中间 230px 栏缝
        ImageIO.write(twoColumnPage(), "png", root.resolve("two_col.png").toFile());

        Files.writeString(dirRoot.resolve("photo.heic"), "not really a heic");
        System.out.println("sample inputs written to " + root.toAbsolutePath());
        System.out.println("  multi.tif  3 frames");
        System.out.println("  book.cbz   p1/p2/p10");
        System.out.println("  book.cb7   2 pages (7z)");
        System.out.println("  dir/       page1/page2/page10 + photo.heic(不支持)");
    }

    /** 一张 A4@200dpi 的文字页，整体旋转 angle 度。 */
    static BufferedImage textPage(double angle) {
        int w = 1654;
        int h = 2339;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(246, 243, 236));
        g.fillRect(0, 0, w, h);
        g.setColor(new Color(30, 30, 30));
        g.setFont(new Font("Serif", Font.PLAIN, 34));
        g.rotate(Math.toRadians(angle), w / 2.0, h / 2.0);
        String[] lines = {
                "The quick brown fox jumps over the lazy dog.",
                "扫描页扶正以后，OCR 才能把每一行读对。",
                "Line three: layout must survive the transform.",
                "Line four: 页码、页眉、页脚都要留在原位。",
                "Line five: nothing sharpened, nothing cropped.",
                "Line six: coordinates map back to the source page.",
                "Line seven: 双页摊开要能识别中缝。",
                "Line eight: 空白页要能跳过。",
        };
        int y = 260;
        for (int i = 0; i < 24; i++) {
            String s = lines[i % lines.length];
            g.drawString(s, 200, y);
            y += 62;
        }
        g.dispose();
        return img;
    }

    /** 一张 A4@200dpi 的双栏文字页：两栏各 14 行，中间留 230px 栏缝。 */
    static BufferedImage twoColumnPage() {
        int w = 1654;
        int h = 2339;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(246, 243, 236));
        g.fillRect(0, 0, w, h);
        g.setColor(new Color(30, 30, 30));
        // 页眉：整行跨栏，用来检验"跨栏块不会填平栏缝"
        g.setFont(new Font("Serif", Font.PLAIN, 26));
        g.drawString("JOURNAL OF LAYOUT ANALYSIS   VOL. 12  NO. 3", 250, 170);

        g.setFont(new Font("Serif", Font.PLAIN, 22));
        String[] left = {
                "Left column line one has enough words",
                "to span most of the column width.",
                "Second paragraph continues here and",
                "keeps going for several lines so that",
                "the projection profile has substance.",
                "Third paragraph adds more text to",
                "make the column look like real body.",
        };
        String[] right = {
                "Right column starts after the gutter",
                "and repeats similar content length.",
                "Reading order must not run across the",
                "gutter, which is the classic failure.",
                "Each column should be listed apart",
                "with its own bounding box and rows.",
                "That is what layout dot jsonl gives.",
        };
        int y = 320;
        for (int i = 0; i < 14; i++) {
            g.drawString(left[i % left.length], 250, y);
            g.drawString(right[i % right.length], 1330, y);
            y += 70;
        }
        g.dispose();
        return img;
    }

    static void writePng(Path file, double angle) throws IOException {
        Files.createDirectories(file.getParent());
        ImageIO.write(textPage(angle), "png", file.toFile());
    }

    /** 多页 TIFF：一个文件里多帧，写序列。 */
    static void writeTiff(Path file, double[] angles) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("tiff").next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(file.toFile())) {
            writer.setOutput(ios);
            writer.prepareWriteSequence(null);
            for (double a : angles) {
                ImageWriteParam param = writer.getDefaultWriteParam();
                writer.writeToSequence(new IIOImage(textPage(a), null, null), param);
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
    }

    /** CBZ：按给定名字顺序写 zip 条目（顺序故意不自然）。 */
    static void writeCbz(Path file, String[] names) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(file))) {
            for (String n : names) {
                zos.putNextEntry(new ZipEntry(n));
                ImageIO.write(textPage(0.8), "png", zos);
                zos.closeEntry();
            }
        }
    }

    /** CB7：7z 包，顺序写条目。 */
    static void write7z(Path file, String[] names) throws IOException {
        try (org.apache.commons.compress.archivers.sevenz.SevenZOutputFile sevenZ =
                     new org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(
                             file.toFile())) {
            for (String n : names) {
                var entry = new org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry();
                entry.setName(n);
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                ImageIO.write(textPage(0.6), "png", baos);
                byte[] bytes = baos.toByteArray();
                entry.setSize(bytes.length);
                sevenZ.putArchiveEntry(entry);
                sevenZ.write(bytes);
                sevenZ.closeArchiveEntry();
            }
        }
    }
}
