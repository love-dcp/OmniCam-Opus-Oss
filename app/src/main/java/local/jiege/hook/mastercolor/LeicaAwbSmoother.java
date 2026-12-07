package local.jiege.hook.mastercolor;

import java.util.Arrays;

/**
 * Temporal smoothing of the preview Leica AWB plane point (M9, M240). The firmwares' zone classification is discrete, so a small change
 * of the window statistics can flip a zone and move the point far for one sample: the median of the last three solutions drops such a
 * flip, and a short first-order filter (time constant TAU_S) removes the remaining steps while following the scene within about a
 * tenth of a second. Plane units are the firmware's gain-plane grid, along which the gain is continuous.
 */
final class LeicaAwbSmoother {
    private static final double TAU_S = 0.08;
    private static final double MAX_DT_S = 2.0;

    private final int[] xs = new int[3], ys = new int[3];
    private int count;
    private double x, y;
    private long lastNs;

    void reset() {
        count = 0;
    }

    /** One solution at time nowNs; returns the smoothed point. */
    int[] add(int rawX, int rawY, long nowNs) {
        xs[count % 3] = rawX;
        ys[count % 3] = rawY;
        final int n = Math.min(++count, 3);
        final double mx = median(xs, n), my = median(ys, n);
        if (count == 1) {
            x = mx;
            y = my;
        } else {
            final double dt = Math.min(MAX_DT_S, Math.max(0.0, (nowNs - lastNs) * 1e-9));
            final double a = 1.0 - Math.exp(-dt / TAU_S);
            x += a * (mx - x);
            y += a * (my - y);
        }
        lastNs = nowNs;
        return new int[] {(int) Math.round(x), (int) Math.round(y)};
    }

    private static double median(int[] v, int n) {
        int[] c = Arrays.copyOf(v, n);
        Arrays.sort(c);
        return (n & 1) == 1 ? c[n / 2] : 0.5 * (c[n / 2 - 1] + c[n / 2]);
    }
}
