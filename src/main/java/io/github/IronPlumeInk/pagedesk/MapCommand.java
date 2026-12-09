package io.github.IronPlumeInk.pagedesk;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 OCR 在输出图上得到的框，换算回原页坐标。
 *
 * 管线里只有刚性变换，链式反算三步：
 * 输出图 -> （去裁边偏移）-> 纠斜后画布 -> （反向旋转）-> 预旋转后画布 -> （反向预旋转）-> 原页。
 * 每步都是"绕各自中心旋转 + 平移"，不做缩放，所以坐标可以精确还原。
 *
 * 用法：
 *   java -jar pagedesk.jar map --transform out/transform.jsonl --boxes boxes.csv
 *   java -jar pagedesk.jar map --transform out/transform.jsonl --boxes - --points
 */
@Command(name = "map",
        mixinStandardHelpOptions = true,
        description = "把 OCR 框从输出图坐标映射回原页坐标（读 transform.jsonl）。")
public class MapCommand implements Callable<Integer> {

    @Option(names = "--transform", required = true, description = "PageDesk 写出的 transform.jsonl")
    Path transform;

    @Option(names = "--boxes", description = "CSV: page,x,y,w,h；传 - 表示从标准输入读")
    String boxes = "-";

    @Option(names = {"-o", "--out"}, description = "输出 CSV 路径（默认标准输出）")
    Path out;

    @Option(names = "--points",
            description = "额外输出 PDF 点坐标（px * 72 / dpi，dpi 来自 transform.jsonl）")
    boolean points;

    @Override
    public Integer call() {
        try {
            Map<String, PageTransform> table = loadTransform(transform);
            if (table.isEmpty()) {
                System.err.println("transform.jsonl 里没有可用记录: " + transform);
                return 2;
            }
            PrintStream ps;
            boolean ownsStream = false;
            if (out != null) {
                ps = new PrintStream(Files.newOutputStream(out), true, StandardCharsets.UTF_8);
                ownsStream = true;
            } else {
                ps = System.out;
            }
            ps.println(points ? "page,sub,x,y,w,h,x_pt,y_pt,w_pt,h_pt" : "page,sub,x,y,w,h");

            BufferedReader reader = "-".equals(boxes)
                    ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
                    : Files.newBufferedReader(Path.of(boxes), StandardCharsets.UTF_8);
            String line;
            int mapped = 0;
            int skipped = 0;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.toLowerCase().startsWith("page,")) continue;
                String[] parts = line.split("[,;\\s]+");
                if (parts.length < 5) {
                    skipped++;
                    continue;
                }
                int page;
                int sub = 1;
                double x, y, w, h;
                try {
                    // 5 列：page,x,y,w,h（单页页图，sub 当 1）
                    // 6 列：page,sub,x,y,w,h（双页拆分后要指明是左半还是右半）
                    if (parts.length >= 6) {
                        page = Integer.parseInt(parts[0].trim());
                        sub = Integer.parseInt(parts[1].trim());
                        x = Double.parseDouble(parts[2]);
                        y = Double.parseDouble(parts[3]);
                        w = Double.parseDouble(parts[4]);
                        h = Double.parseDouble(parts[5]);
                    } else {
                        page = Integer.parseInt(parts[0].trim());
                        x = Double.parseDouble(parts[1]);
                        y = Double.parseDouble(parts[2]);
                        w = Double.parseDouble(parts[3]);
                        h = Double.parseDouble(parts[4]);
                    }
                } catch (NumberFormatException e) {
                    skipped++;
                    continue;
                }
                PageTransform xf = table.get(page + ":" + sub);
                if (xf == null) {
                    skipped++;
                    continue;
                }
                double[] box = xf.mapBox(x, y, w, h);
                if (points && xf.dpi() > 0) {
                    double scale = 72.0 / xf.dpi();
                    ps.printf(java.util.Locale.ROOT, "%d,%d,%.1f,%.1f,%.1f,%.1f,%.2f,%.2f,%.2f,%.2f%n",
                            page, sub, box[0], box[1], box[2], box[3],
                            box[0] * scale, box[1] * scale, box[2] * scale, box[3] * scale);
                } else {
                    ps.printf(java.util.Locale.ROOT, "%d,%d,%.1f,%.1f,%.1f,%.1f%n",
                            page, sub, box[0], box[1], box[2], box[3]);
                }
                mapped++;
            }
            if (!"-".equals(boxes)) reader.close();
            if (ownsStream) ps.close();
            System.err.printf("已映射 %d 框，跳过 %d 行%n", mapped, skipped);
            return 0;
        } catch (IOException e) {
            System.err.println("失败: " + e.getMessage());
            return 2;
        }
    }

    private static final Pattern NUM = Pattern.compile("\"([a-z_]+)\":\\s*(-?[0-9.]+)");

    private static Map<String, PageTransform> loadTransform(Path file) throws IOException {
        Map<String, PageTransform> table = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                Map<String, Double> nums = new HashMap<>();
                Matcher m = NUM.matcher(line);
                while (m.find()) nums.put(m.group(1), Double.parseDouble(m.group(2)));
                if (!nums.containsKey("page")) continue;
                int page = nums.get("page").intValue();
                int sub = nums.containsKey("sub") ? nums.get("sub").intValue() : 1;
                table.put(page + ":" + sub, new PageTransform(
                        i(nums, "raw_w"), i(nums, "raw_h"), d(nums, "pre_rotate"),
                        i(nums, "pre_w"), i(nums, "pre_h"), d(nums, "angle_deg"),
                        i(nums, "desk_w"), i(nums, "desk_h"), i(nums, "dst_w"), i(nums, "dst_h"),
                        i(nums, "crop_x"), i(nums, "crop_y"), i(nums, "dpi")));
            }
        }
        return table;
    }

    private static int i(Map<String, Double> m, String k) {
        Double v = m.get(k);
        return v == null ? 0 : v.intValue();
    }

    private static double d(Map<String, Double> m, String k) {
        Double v = m.get(k);
        return v == null ? 0 : v;
    }
}
