package io.github.IronPlumeInk.pagedesk;

import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 命令行路径的容错转换。
 *
 * <p>Windows 上 JVM 用系统 ANSI 代码页解释命令行参数，凡是那个代码页里没有的字符
 * （日文「・」「～」「髙」、部分异体字、emoji）都会变成 {@code ?}，
 * 于是 {@code Path.of} 直接抛 {@code InvalidPathException: Illegal char <?>}，
 * picocli 打一屏用法出来，用户根本看不出是编码问题。
 *
 * <p>这里在解析阶段补救：如果拿到的名字里有 {@code ?}，就在同目录里按名字找，
 * 把 {@code ?} 当单字符通配。只有**唯一匹配**才采用，多个匹配就原样交回去——
 * 猜错文件比报错更糟。
 */
public class PathRepair implements CommandLine.ITypeConverter<Path> {

    @Override
    public Path convert(String value) {
        Path direct = null;
        try {
            direct = Path.of(value);
        } catch (RuntimeException ignored) {
            // 含非法字符，走修复路径
        }
        if (direct != null && Files.exists(direct)) return direct;
        Path repaired = repair(value);
        if (repaired != null) {
            System.err.println("提示: 路径里有当前代码页无法表示的字符，已按目录里的唯一匹配恢复为 " + repaired);
            return repaired;
        }
        if (direct != null) return direct;
        throw new CommandLine.TypeConversionException(
                "路径含当前代码页无法表示的字符（控制台把它变成了 ?）: " + value);
    }

    static Path repair(String value) {
        if (value == null || !value.contains("?")) return null;
        String rest = value;
        Path acc = null;
        if (rest.length() >= 2 && rest.charAt(1) == ':' && Character.isLetter(rest.charAt(0))) {
            acc = Path.of(rest.substring(0, 2) + "\\");
            rest = rest.substring(2);
        } else if (rest.startsWith("\\") || rest.startsWith("/")) {
            return null;   // UNC 与根路径不猜
        }
        List<String> parts = new ArrayList<>();
        for (String s : rest.split("[\\\\/]")) {
            if (!s.isEmpty()) parts.add(s);
        }
        if (parts.isEmpty()) return null;

        boolean fixed = false;
        for (String seg : parts) {
            Path direct = null;
            try {
                direct = acc == null ? Path.of(seg) : acc.resolve(seg);
            } catch (RuntimeException ignored) {
                // 这一段本身含非法字符，只能靠匹配
            }
            if (direct != null && Files.exists(direct)) {
                acc = direct;
                continue;
            }
            Path hit = uniqueMatch(acc == null ? Path.of(".") : acc, seg);
            if (hit == null) return null;
            acc = hit;
            fixed = true;
        }
        return fixed ? acc : null;
    }

    /** 在 dir 的直接子项里找名字与 pattern 唯一匹配的那个（{@code ?} 当单字符通配）。 */
    private static Path uniqueMatch(Path dir, String pattern) {
        if (!Files.isDirectory(dir)) return null;
        StringBuilder re = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '?') re.append('.');
            else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) re.append('\\').append(c);
            else re.append(c);
        }
        Pattern p = Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE);
        List<Path> hits = new ArrayList<>();
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(f -> p.matcher(f.getFileName().toString()).matches()).limit(8).forEach(hits::add);
        } catch (Exception e) {
            return null;
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }
}