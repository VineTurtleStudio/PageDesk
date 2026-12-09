package io.github.IronPlumeInk.pagedesk;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

/** 灰度页图落盘：PNG 无损，JPEG 可控质量。 */
public final class OutputWriter {

    private OutputWriter() {
    }

    public static void write(GrayImage img, Path target, String format, float quality) throws IOException {
        Files.createDirectories(target.getParent());
        var buffered = img.toBufferedImage();
        String fmt = format.toLowerCase();
        if (fmt.equals("png")) {
            ImageIO.write(buffered, "png", target.toFile());
            return;
        }
        if (!fmt.equals("jpg") && !fmt.equals("jpeg")) {
            throw new IllegalArgumentException("仅支持 png / jpg，收到: " + format);
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw new IOException("JVM 没有 JPEG 编码器");
        ImageWriter writer = writers.next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(Math.max(0.1f, Math.min(1.0f, quality)));
        try (ImageOutputStream out = ImageIO.createImageOutputStream(target.toFile())) {
            writer.setOutput(out);
            writer.write(null, new IIOImage(buffered, null, null), param);
        } finally {
            writer.dispose();
        }
    }
}
