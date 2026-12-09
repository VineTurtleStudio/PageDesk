package io.github.IronPlumeInk.pagedesk;

/**
 * 一页的刚性变换，用于把输出图坐标精确换回原页坐标。
 *
 * 管线只做刚性变换（旋转 + 平移），不做缩放，链式反算：
 * 输出图 --(去裁边偏移)--> 纠斜后画布 --(反向旋转)--> 预旋转后画布 --(反向预旋转)--> 原页。
 *
 * 屏幕坐标下旋转矩阵为 [[cos, -sin], [sin, cos]]，顺时针为正，与 {@link Rotator} 一致。
 */
public record PageTransform(int rawW, int rawH, double preRotate, int preW, int preH,
                            double angle, int deskW, int deskH, int dstW, int dstH,
                            int cropX, int cropY, int dpi) {

    public static final int NO_CROP = -1;

    /** 输出图坐标 -> 原页坐标。 */
    public double[] mapPoint(double x, double y) {
        double offX = cropX == NO_CROP ? 0 : cropX;
        double offY = cropY == NO_CROP ? 0 : cropY;
        double[] desk = {x + offX, y + offY};
        double[] pre = rotate(desk, -angle, deskW / 2.0, deskH / 2.0, preW / 2.0, preH / 2.0);
        return rotate(pre, -preRotate, preW / 2.0, preH / 2.0, rawW / 2.0, rawH / 2.0);
    }

    /** 输出图上的轴对齐框 -> 原页上的轴对齐外接框。 */
    public double[] mapBox(double x, double y, double w, double h) {
        double minX = Double.MAX_VALUE;
        double minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        for (double[] corner : new double[][]{{x, y}, {x + w, y}, {x, y + h}, {x + w, y + h}}) {
            double[] p = mapPoint(corner[0], corner[1]);
            minX = Math.min(minX, p[0]);
            maxX = Math.max(maxX, p[0]);
            minY = Math.min(minY, p[1]);
            maxY = Math.max(maxY, p[1]);
        }
        minX = Math.max(0, minX);
        minY = Math.max(0, minY);
        maxX = Math.min(rawW, maxX);
        maxY = Math.min(rawH, maxY);
        return new double[]{minX, minY, Math.max(0, maxX - minX), Math.max(0, maxY - minY)};
    }

    private static double[] rotate(double[] p, double angleDeg,
                                   double fx, double fy, double tx, double ty) {
        double a = Math.toRadians(angleDeg);
        double cos = Math.cos(a);
        double sin = Math.sin(a);
        double dx = p[0] - fx;
        double dy = p[1] - fy;
        return new double[]{cos * dx - sin * dy + tx, sin * dx + cos * dy + ty};
    }
}
