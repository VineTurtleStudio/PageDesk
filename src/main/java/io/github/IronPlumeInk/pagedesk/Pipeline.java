package io.github.IronPlumeInk.pagedesk;

/**
 * 单页处理管线。顺序：纠斜 -> 统计 -> 裁边（默认关闭）-> 底色压平 -> 去斑 -> 锐化（默认关闭）。
 * 只处理当前这一页，不缓存历史页，长文档内存占用恒定。
 *
 * 为 OCR 版面还原，管线只做刚性几何变换（旋转）与灰度定点运算，
 * 不缩放、不二值化，像素与原始页一一对应。
 */
public final class Pipeline {

    public record Options(boolean deskew, double maxAngle, boolean crop, boolean clean,
                          boolean despeckle, double sharpen, String preset, boolean perspective,
                          boolean print, int printWhite, int printBlack) {

        /** 不带印刷还原阈值的构造：用默认白点/黑点。 */
        public Options(boolean deskew, double maxAngle, boolean crop, boolean clean,
                       boolean despeckle, double sharpen, String preset, boolean perspective,
                       boolean print) {
            this(deskew, maxAngle, crop, clean, despeckle, sharpen, preset, perspective,
                    print, PrintCleaner.DEFAULT_WHITE, PrintCleaner.DEFAULT_BLACK);
        }
    }

    public record Outcome(GrayImage image, double angle, double confidence, boolean rotated,
                          BorderCropper.Box box, boolean cropped, PageStats.Stats stats,
                          String presetUsed, boolean cleaned, String note,
                          int sourceWidth, int sourceHeight, int deskWidth, int deskHeight,
                          int fillLevel, QuadDetector.Quad quad) {
    }

    public static final double MIN_ROTATE_ANGLE = 0.15;
    /**
     * 常规压平的上限。除法压平会把渐变插图当脏底除掉且不可恢复，
     * 所以照片块占比超过 3% 的页不走整页压平，改交给 {@link PaperWhitener}
     * 做"压白纸底、保住图块"的净化（见 {@link #MAX_PHOTO_RATIO_FOR_MIXED}）。
     */
    public static final double MAX_PHOTO_RATIO_FOR_CLEAN = 0.03;
    /**
     * 图文混排页的上限：照片占比在 3%~55% 之间时，走"涂白但保护图块"的净化；
     * 超过 55% 说明这页主体就是图（漫画、画册、整版插图），压了反而伤图。
     */
    public static final double MAX_PHOTO_RATIO_FOR_MIXED = 0.55;

    public static Outcome process(GrayImage input, Options o) {
        GrayImage img = input;
        int srcW = input.width;
        int srcH = input.height;
        double angle = 0;
        double confidence = 0;
        boolean rotated = false;
        StringBuilder note = new StringBuilder();

        // 透视必须排在纠斜前面：梯形拉正之后，剩余倾斜才是一个干净的小角度
        QuadDetector.Quad quad = null;
        if (o.perspective()) {
            QuadDetector.Quad q = QuadDetector.detect(img);
            if (q == null) {
                note.append("透视跳过(未检出页面四边) ");
            } else if (q.nearFullFrame(img.width, img.height)) {
                note.append("透视跳过(页面已铺满整幅) ");
            } else {
                GrayImage warped = Perspective.warp(img, q);
                if (warped != null) {
                    quad = q;
                    img = warped;
                    note.append(String.format("透视校正(覆盖率 %.0f%% 残差 %.1fpx) ",
                            q.coverage(srcW, srcH) * 100, q.conf()));
                } else {
                    note.append("透视跳过(四边形退化) ");
                }
            }
        }

        int fillLevel = o.print() ? 255 : Rotator.borderLevel(img);

        if (o.deskew()) {
            SkewEstimator.Result r = SkewEstimator.estimate(img, o.maxAngle());
            angle = r.angleDeg();
            confidence = r.confidence();
            if (r.reliable() && Math.abs(r.angleDeg()) >= MIN_ROTATE_ANGLE) {
                img = Rotator.rotate(img, r.angleDeg(), fillLevel);
                rotated = true;
            } else if (!r.reliable()) {
                note.append("纠斜跳过(置信度不足) ");
            } else {
                note.append("纠斜跳过(角度可忽略) ");
            }
        }

        PageStats.Stats stats = PageStats.analyze(img);
        String preset = o.preset();
        if ("auto".equals(preset)) {
            preset = stats.suggestion().equals("photo") ? "photo" : "text";
        }

        // 版心永远算：即使不裁边，下游也需要知道"内容区在哪"，才能判断页边距与栏位
        int deskW = img.width;
        int deskH = img.height;
        BorderCropper.Box box = BorderCropper.contentBox(img, 0.015);
        boolean cropped = false;
        if (o.crop()) {
            if (box != null) {
                img = BorderCropper.crop(img, box);
                cropped = true;
            } else {
                note.append("裁边跳过(找不到可靠包围盒) ");
            }
        }

        boolean cleaned = false;
        // 写进 metrics 与控制台的"预设"：净化成功的混排页单独记 mixed，
        // 印刷还原记 print，否则会出现"预设=photo"和"压平(保护图块 …)"同行的自相矛盾。
        String presetUsed = preset;
        if (o.clean()) {
            double photoRatio = stats.photoRatio();
            if (o.print()) {
                PrintCleaner.Report rep = PrintCleaner.restore(img, o.printWhite(), o.printBlack());
                cleaned = rep.cleaned();
                if (cleaned) {
                    presetUsed = "print";
                    // 保护占比高 = 这页有大块暗区（整版插图），那一条不会被刷白，讲清楚；
                    // 阴影占比高 = 有整片纸被压暗、已经抬回纯白，这跟"保护"是两回事
                    note.append(rep.protectedRatio() > 0.10
                            ? String.format("印刷还原(保护图块 %.0f%%) ", rep.protectedRatio() * 100)
                            : "印刷还原(纸底纯白) ");
                    if (rep.shadowRatio() > 0.005) {
                        note.append(String.format("阴影还原 %.0f%% ", rep.shadowRatio() * 100));
                    }
                    if (rep.borderRatio() > 0.0005) {
                        note.append(String.format("去黑边 %.1f%% ", rep.borderRatio() * 100));
                    }
                } else {
                    note.append("印刷还原跳过(整页是图或偏暗) ");
                }
            } else {
                // 门控看的是"用户显式指定的预置"，不是解析后的 preset：
                // auto 会把照片块 >30% 的页解析成 photo，而那正是混排净化最该处理的一档。
                boolean photoPreset = "photo".equals(o.preset());
                if (photoRatio <= MAX_PHOTO_RATIO_FOR_CLEAN) {
                    cleaned = BackgroundFlattener.flatten(img);
                    if (!cleaned) note.append("压平跳过(偏暗或均匀页) ");
                } else if (photoPreset || photoRatio > MAX_PHOTO_RATIO_FOR_MIXED) {
                    note.append(String.format("含照片(%.0f%%),跳过压平 ", photoRatio * 100));
                } else {
                    cleaned = PaperWhitener.clean(img, MAX_PHOTO_RATIO_FOR_MIXED);
                    if (cleaned) presetUsed = "mixed";
                    note.append(cleaned
                            ? String.format("压平(保护图块 %.0f%%) ", photoRatio * 100)
                            : String.format("含照片(%.0f%%),跳过压平 ", photoRatio * 100));
                }
            }
        }

        if (o.despeckle() && !"photo".equals(preset)) {
            Enhancer.median3x3(img);
        }

        double amount = "photo".equals(preset) ? o.sharpen() * 0.6 : o.sharpen();
        Enhancer.unsharp(img, 1.2, amount, 3);

        // box 始终是"纠斜后画布"坐标系里的版心；裁边时它同时也是裁切框
        return new Outcome(img, angle, confidence, rotated, box, cropped, stats, presetUsed, cleaned,
                note.toString().trim(), srcW, srcH, deskW, deskH, fillLevel, quad);
    }
}
