package io.github.IronPlumeInk.pagedesk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * EXIF 方向（Orientation）读取与纠正。
 *
 * 手机拍照、部分扫描仪导出的 JPEG/TIFF 会带 Orientation 标记，而 ImageIO 读像素时**不会**应用它，
 * 结果图是躺倒/镜像的。这类输入直接进 OCR，版面就全错了，所以必须自己读、自己转。
 *
 * 只解析 JPEG 的 APP1(Exif) 与 TIFF 的 IFD0，够用了——只关心 tag 0x0112 一个值。
 */
public final class ExifOrientation {

    private ExifOrientation() {
    }

    /** 读文件的 Orientation（1..8）；读不到或格式不认识时返回 1（表示无需处理）。 */
    public static int read(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(4096);
            if (head.length < 8) return 1;
            if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8) {
                return readJpeg(in, head);
            }
            if (isTiff(head)) {
                return readTiff(head, 0);
            }
            return 1;
        } catch (IOException | RuntimeException e) {
            return 1;
        }
    }

    private static boolean isTiff(byte[] b) {
        return b.length >= 8
                && ((b[0] == 'I' && b[1] == 'I') || (b[0] == 'M' && b[1] == 'M'));
    }

    /** 逐段跳过 JPEG 标记，找到 APP1 里的 Exif TIFF 块。 */
    private static int readJpeg(InputStream in, byte[] head) throws IOException {
        int pos = 2;
        while (true) {
            // 找下一个 0xFF 标记
            while (pos + 3 < head.length && (head[pos] & 0xFF) != 0xFF) pos++;
            if (pos + 3 >= head.length) return 1;
            int marker = head[pos + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) return 1; // 到图像数据/SOI 结束，不再有 EXIF
            int len = ((head[pos + 2] & 0xFF) << 8) | (head[pos + 3] & 0xFF);
            if (len < 2) return 1;
            if (marker == 0xE1 && pos + 3 + 6 <= head.length
                    && head[pos + 4] == 'E' && head[pos + 5] == 'x'
                    && head[pos + 6] == 'i' && head[pos + 7] == 'f') {
                int tiffStart = pos + 10; // 跳过 "Exif\0\0"
                return readTiff(head, tiffStart);
            }
            pos += 2 + len;
        }
    }

    /** 读 TIFF 结构（大端/小端）里 IFD0 的 Orientation。 */
    private static int readTiff(byte[] b, int base) {
        if (base + 8 > b.length) return 1;
        boolean little = b[base] == 'I';
        int ifdOffset = readInt(b, base + 4, little);
        int ifd = base + ifdOffset;
        if (ifd + 2 > b.length || ifdOffset < 8) return 1;
        int count = readShort(b, ifd, little);
        if (count <= 0 || count > 512) return 1;
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + i * 12;
            if (entry + 12 > b.length) return 1;
            int tag = readShort(b, entry, little);
            if (tag == 0x0112) {
                int type = readShort(b, entry + 2, little);
                long value;
                if (type == 3) { // SHORT
                    value = readShort(b, entry + 8, little);
                } else if (type == 4) { // LONG
                    value = readInt(b, entry + 8, little);
                } else {
                    return 1;
                }
                int v = (int) value;
                return (v >= 1 && v <= 8) ? v : 1;
            }
        }
        return 1;
    }

    private static int readShort(byte[] b, int off, boolean little) {
        int b0 = b[off] & 0xFF;
        int b1 = b[off + 1] & 0xFF;
        return little ? (b0 | (b1 << 8)) : ((b0 << 8) | b1);
    }

    private static int readInt(byte[] b, int off, boolean little) {
        int b0 = b[off] & 0xFF;
        int b1 = b[off + 1] & 0xFF;
        int b2 = b[off + 2] & 0xFF;
        int b3 = b[off + 3] & 0xFF;
        return little
                ? (b0 | (b1 << 8) | (b2 << 16) | (b3 << 24))
                : ((b0 << 24) | (b1 << 16) | (b2 << 8) | b3);
    }

    /** 按 EXIF 方向把像素摆正（返回新图，不修改入参）。 */
    public static GrayImage apply(GrayImage src, int orientation) {
        if (orientation <= 1 || orientation > 8) return src;
        int w = src.width;
        int h = src.height;
        boolean swap = orientation >= 5;
        int ow = swap ? h : w;
        int oh = swap ? w : h;
        GrayImage out = new GrayImage(ow, oh);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int dx;
                int dy;
                switch (orientation) {
                    case 2 -> { dx = w - 1 - x; dy = y; }
                    case 3 -> { dx = w - 1 - x; dy = h - 1 - y; }
                    case 4 -> { dx = x; dy = h - 1 - y; }
                    case 5 -> { dx = y; dy = x; }
                    case 6 -> { dx = h - 1 - y; dy = x; }
                    case 7 -> { dx = h - 1 - y; dy = w - 1 - x; }
                    default -> { dx = y; dy = w - 1 - x; }
                }
                out.data[dy * ow + dx] = src.data[row + x];
            }
        }
        return out;
    }
}
