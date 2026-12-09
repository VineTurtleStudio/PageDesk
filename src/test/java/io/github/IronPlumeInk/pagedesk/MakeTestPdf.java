package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * 测试辅助：把一张 PNG 包成单页 PDF，用来验证 PDF 渲染链路。
 * 运行：java -cp "target/pagedesk.jar;target/test-classes" ...MakeTestPdf <png> <pdf>
 */
public final class MakeTestPdf {

    public static void main(String[] args) throws Exception {
        File png = new File(args.length > 0 ? args[0] : "build/selfcheck/2_skewed.png");
        File pdf = new File(args.length > 1 ? args[1] : "build/selfcheck/2_skewed.pdf");
        BufferedImage image = ImageIO.read(png);
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            page.setMediaBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(595, 842));
            doc.addPage(page);
            var xobj = LosslessFactory.createFromImage(doc, image);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(xobj, 0, 0, 595, 842);
            }
            doc.save(pdf);
        }
        System.out.println("写出 " + pdf.getAbsolutePath());
    }
}
