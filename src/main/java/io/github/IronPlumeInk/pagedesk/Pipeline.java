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
                          boolean despeckle, double sharpen, String preset) {
    }

    public record Outcome(GrayImage image, double angle, double confidence, boolean rotated,
                          BorderCropper.Box box, boolean cropped, PageStats.Stats stats,
                          String presetUsed, boolean cleaned, String note,
                          int sourceWidth, int sourceHeight, int deskWidth, int deskHeight,
                          int fillLevel) {
    }

    public static final double MIN_ROTATE_ANGLE = 0.15;
    /**
     * 含照片页的压平上限。除法压平会把渐变插图当脏底除掉且不可恢复，
     * 所以整页只要照片块占比超过 3% 就跳过压平（只纠斜+裁边+轻度锐化）。
     */
    public static final double MAX_PHOTO_RATIO_FOR_CLEAN = 0.03;

    public static Outcome process(GrayImage input, Options o) {
        GrayImage img = input;
        int srcW = input.width;
        int srcH = input.height;
        double angle = 0;
        double confidence = 0;
        boolean rotated = false;
        int fillLevel = Rotator.borderLevel(input);
        StringBuilder note = new StringBuilder();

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
        if (o.clean()) {
            if (stats.photoRatio() > MAX_PHOTO_RATIO_FOR_CLEAN) {
                note.append(String.format("含照片(%.0f%%),跳过压平 ", stats.photoRatio() * 100));
            } else {
                cleaned = BackgroundFlattener.flatten(img);
                if (!cleaned) note.append("压平跳过(偏暗或均匀页) ");
            }
        }

        if (o.despeckle() && !"photo".equals(preset)) {
            Enhancer.median3x3(img);
        }

        double amount = "photo".equals(preset) ? o.sharpen() * 0.6 : o.sharpen();
        Enhancer.unsharp(img, 1.2, amount, 3);

        // box 始终是"纠斜后画布"坐标系里的版心；裁边时它同时也是裁切框
        return new Outcome(img, angle, confidence, rotated, box, cropped, stats, preset, cleaned,
                note.toString().trim(), srcW, srcH, deskW, deskH, fillLevel);
    }
}
