package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Calendar;

/**
 * 把处理后的页图重新装回 PDF：一页一张图，页尺寸沿用原页的物理尺寸（点），
 * 图片铺满整页。这样 OCR 工具拿到的 PDF 与原书几何一致，页码、页边距、坐标都对得上。
 *
 * 图像的压缩是可选的：默认 JPEG（体积小，OCR 足够），--pdf-lossless 走 Flate 无损。
 * 注意：PDFBox 会把已压缩的图像流留在内存里直到 save()，页数极多时内存随之增长。
 */
public final class PdfPackager implements AutoCloseable {

    private final PDDocument doc = new PDDocument();
    private final boolean lossless;
    private final float quality;
    private int pages;

    public PdfPackager(boolean lossless, float quality) {
        this.lossless = lossless;
        this.quality = Math.max(0.1f, Math.min(1.0f, quality));
        PDDocumentInformation info = new PDDocumentInformation();
        info.setProducer("PageDesk");
        info.setCreationDate(Calendar.getInstance());
        doc.setDocumentInformation(info);
    }

    public void addPage(GrayImage img, float widthPt, float heightPt) throws IOException {
        float w = widthPt > 0 ? widthPt : 595f;
        float h = heightPt > 0 ? heightPt : 842f;
        BufferedImage bi = img.toBufferedImage();
        PDImageXObject xobj = lossless
                ? LosslessFactory.createFromImage(doc, bi)
                : JPEGFactory.createFromImage(doc, bi, quality);
        PDPage page = new PDPage(new PDRectangle(w, h));
        doc.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.drawImage(xobj, 0, 0, w, h);
        }
        pages++;
    }

    public int pageCount() {
        return pages;
    }

    public void save(Path target) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) java.nio.file.Files.createDirectories(parent);
        doc.save(target.toFile());
    }

    @Override
    public void close() throws IOException {
        doc.close();
    }
}
