package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferUShort;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 生成边界场景样张：EXIF 旋转的 JPEG、16 位灰度 PNG、加密 PDF。 */
public final class MakeSamples {

    public static void main(String[] args) throws Exception {
        Path dir = Path.of("build/edge");
        Files.createDirectories(dir);
        makeExifJpeg(dir.resolve("1_exif6.jpg"), 6);
        makeGray16(dir.resolve("2_gray16.png"));
        makeProtectedPdf(dir.resolve("3_locked.pdf"), "s3cret");
        makeSpreadPdf(dir.resolve("4_spread.pdf"));
        System.out.println("样张已写入 " + dir.toAbsolutePath());
    }

    /**
     * 三页 PDF：白缝双页 / 阴影缝双页 / 正常竖版单页。
     * 用来验证跨页拆分、页序与"回写 PDF 后页尺寸是否与原页一致"。
     */
    static void makeSpreadPdf(Path out) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            addSpreadPage(doc, false);
            addSpreadPage(doc, true);
            addPortraitPage(doc);
            doc.save(out.toFile());
        }
    }

    private static void addSpreadPage(PDDocument doc, boolean shadow) throws IOException {
        int w = 3508;
        int h = 2480;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.BLACK);
        g.setFont(new Font("Serif", Font.PLAIN, 30));
        // 两页正文各排到自己的页边，中间只留装订线——真实摊开扫描就是这个样子
        drawColumn(g, 150, 1650, "LEFT PAGE OF A SPREAD");
        drawColumn(g, 1860, 3360, "RIGHT PAGE OF A SPREAD");
        if (shadow) {
            for (int x = 1650; x < 1860; x++) {
                int v = (int) (255 * (0.35 + 0.5 * Math.abs(x - 1755) / 105.0));
                g.setColor(new Color(v, v, v));
                g.drawLine(x, 0, x, h);
            }
        }
        g.dispose();
        addImagePage(doc, img, 841.89f, 595.28f);
    }

    private static void addPortraitPage(PDDocument doc) throws IOException {
        int w = 2480;
        int h = 3508;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.BLACK);
        g.setFont(new Font("Serif", Font.PLAIN, 26));
        drawColumn(g, 180, 2300, "PORTRAIT PAGE");
        g.dispose();
        addImagePage(doc, img, 595.28f, 841.89f);
    }

    private static void drawColumn(Graphics2D g, int x0, int x1, String title) {
        g.drawString(title, x0, 120);
        int span = x1 - x0;
        for (int i = 0; i < 30; i++) {
            int y = 200 + i * 70;
            for (int k = 0; k < 3; k++) {
                g.drawString("line " + (i + 1) + " sample text", x0 + k * span / 3, y);
            }
        }
    }

    private static void addImagePage(PDDocument doc, BufferedImage img, float wPt, float hPt)
            throws IOException {
        PDPage page = new PDPage(new org.apache.pdfbox.pdmodel.common.PDRectangle(wPt, hPt));
        doc.addPage(page);
        var xobj = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, img);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.drawImage(xobj, 0, 0, wPt, hPt);
        }
    }

    /** 画一张"竖排文字"的图，但存成 orientation=6 的 JPEG——正常看图软件会把它转正。 */
    static void makeExifJpeg(Path out, int orientation) throws IOException {
        int w = 1200;
        int h = 1600;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.BLACK);
        g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 36));
        for (int i = 0; i < 12; i++) {
            g.drawString("第 " + (i + 1) + " 行：EXIF 方向测试文本", 60, 160 + i * 70);
        }
        g.dispose();

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", bos);
        byte[] jpeg = bos.toByteArray();

        byte[] app1 = app1Segment(orientation);
        byte[] merged = new byte[jpeg.length + app1.length];
        // 保留 SOI 两字节，把 APP1 插在其后
        System.arraycopy(jpeg, 0, merged, 0, 2);
        System.arraycopy(app1, 0, merged, 2, app1.length);
        System.arraycopy(jpeg, 2, merged, 2 + app1.length, jpeg.length - 2);
        Files.write(out, merged);
    }

    /** 构造只含一个 Orientation 项的 APP1/Exif 段（自检也复用）。 */
    static byte[] app1Segment(int orientation) {
        byte[] tiff = {
                'I', 'I', 42, 0, 8, 0, 0, 0,          // TIFF 头（小端，IFD0 偏移 8）
                1, 0,                                  // 1 个条目
                0x12, 0x01, 3, 0, 1, 0, 0, 0,          // tag 0x0112, SHORT, count 1
                (byte) orientation, 0, 0, 0,           // 值
                0, 0, 0, 0                             // 下一个 IFD
        };
        int len = 2 + 6 + tiff.length;
        byte[] app1 = new byte[2 + len];
        app1[0] = (byte) 0xFF;
        app1[1] = (byte) 0xE1;
        app1[2] = (byte) ((len >> 8) & 0xFF);
        app1[3] = (byte) (len & 0xFF);
        app1[4] = 'E';
        app1[5] = 'x';
        app1[6] = 'i';
        app1[7] = 'f';
        app1[8] = 0;
        app1[9] = 0;
        System.arraycopy(tiff, 0, app1, 10, tiff.length);
        return app1;
    }

    /** 16 位灰度 PNG：中间调 0x8000，若被当成 8 位或被 sRGB 抬亮都会明显偏离。 */
    static void makeGray16(Path out) throws IOException {
        int w = 800;
        int h = 600;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_USHORT_GRAY);
        short[] raster = ((DataBufferUShort) img.getRaster().getDataBuffer()).getData();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                raster[y * w + x] = (short) 0x8000;
            }
        }
        ImageIO.write(img, "png", out.toFile());
    }

    static void makeProtectedPdf(Path out, String password) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 16);
                cs.newLineAtOffset(72, 720);
                cs.showText("Protected sample page for PageDesk.");
                cs.endText();
            }
            AccessPermission ap = new AccessPermission();
            StandardProtectionPolicy policy = new StandardProtectionPolicy(password, password, ap);
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            doc.save(out.toFile());
        }
    }
}
