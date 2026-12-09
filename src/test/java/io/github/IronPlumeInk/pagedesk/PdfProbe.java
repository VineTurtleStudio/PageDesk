package io.github.IronPlumeInk.pagedesk;

import org.apache.pdfbox.Loader;

import java.nio.file.Path;

/** 读回一个 PDF，打印每页物理尺寸（点），用于核对回写结果。 */
public final class PdfProbe {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("用法: PdfProbe <file.pdf>");
            return;
        }
        try (var doc = Loader.loadPDF(Path.of(args[0]).toFile())) {
            System.out.println("页数=" + doc.getNumberOfPages());
            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                var r = doc.getPage(i).getMediaBox();
                System.out.printf("第 %d 页: %.1f x %.1f pt%n", i + 1, r.getWidth(), r.getHeight());
            }
        }
    }
}
