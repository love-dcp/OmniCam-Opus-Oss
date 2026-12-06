package local.jiege.hook.natural;

import android.graphics.Bitmap;

/**
 * "进一步柔化" for the natural photo mode, applied to the saved still.
 *
 * <p>The X9 Ultra does this inside the tone transfer: {@code natural_mode.cpp} rewrites the guided
 * filter's eps from 1e-7 to whatever the slider asks for. On the X8 Ultra that library carries
 * neither the symbol ({@code TmcDownTransModule} does not exist; the class is {@code DownTransform})
 * nor a 1e-7 immediate anywhere (the only eps-sized constant in the file is 1e-6), so the native
 * half cannot be ported. The softening is done here instead, on the picture the camera saved.
 *
 * <p>It is a soft-focus blend, not a gaussian: the frame is blurred at half size and that layer is
 * mixed back over the full-size one. Half size is enough - a soft layer carries no high frequency
 * of its own - and it keeps a 12 MP frame in the low hundreds of milliseconds.
 *
 * <p>Slider mapping: 1 % is a barely visible haze, 100 % is a clear soft-focus look. Radius grows
 * linearly, opacity with the square root, so the low end of the slider still does something.
 */
final class NaturalSoftenBlur {
    private static final String TAG = "NaturalSoften";

    /** Four box passes read as a gaussian; three still show the box kernel on a large radius. */
    private static final int PASSES = 4;
    /** Blur radius at 100 %, as a fraction of the short side, measured on the half-size layer. */
    private static final float RADIUS_PER_FULL = 0.008f;
    /** Opacity of the soft layer at 100 %. Higher than this reads as a focus miss, not as softening. */
    private static final float ALPHA_MAX = 0.6f;

    private NaturalSoftenBlur() {}

    /**
     * Softens {@code bitmap} in place. Returns false when nothing was touched (no strength, or a
     * frame too small to be worth it).
     */
    static boolean apply(Bitmap bitmap, int percent) {
        if (percent <= 0) return false;
        float strength = Math.min(100, percent) / 100f;
        float radius = RADIUS_PER_FULL * strength;
        float alpha = ALPHA_MAX * (float) Math.sqrt(strength);
        return mixWithBlur(bitmap, alpha, radius, "soften " + percent + "%");
    }

    /**
     * Takes local contrast out of {@code bitmap}, which is what "关闭局部对比度增强" and "关闭长焦反差增强"
     * ask for: the frame is mixed with a blurred copy of itself, so the mid-frequency swing between a
     * pixel and its neighbourhood shrinks while the overall tone stays where the camera put it.
     *
     * <p>That is the same arithmetic as a negative unsharp mask ({@code out = in - a*(in - blur)}), the
     * only difference to {@link #apply} being a much smaller radius: this is about the local contrast
     * the vendor's LCE adds, not about soft focus, so the radius stays a few pixels at half size.
     *
     * @param alpha          0..1, how much of the local contrast to take out
     * @param radiusFraction blur radius as a fraction of the short side, on the half-size layer
     */
    static boolean flatten(Bitmap bitmap, float alpha, float radiusFraction, String why) {
        if (alpha <= 0f || radiusFraction <= 0f) return false;
        return mixWithBlur(bitmap, Math.min(0.9f, alpha), radiusFraction, why);
    }

    /** Blurs a half-size copy and mixes it back over the full frame; returns false when nothing ran. */
    private static boolean mixWithBlur(Bitmap bitmap, float alpha, float radiusFraction, String label) {
        if (bitmap == null || alpha <= 0f || radiusFraction <= 0f) return false;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width < 64 || height < 64) return false;

        int shortSide = Math.min(width, height);
        int halfWidth = Math.max(1, width / 2);
        int halfHeight = Math.max(1, height / 2);

        long started = System.currentTimeMillis();
        int[] small = downscale(bitmap, halfWidth, halfHeight);
        if (small == null) return false;

        int radius = Math.max(1, Math.round(radiusFraction * shortSide / 2f));
        blur(small, halfWidth, halfHeight, radius);
        long blurred = System.currentTimeMillis();

        Sample sample = new Sample(small, halfWidth, halfHeight, width, height);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                row[x] = blend(row[x], sample.at(x, y), alpha);
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1);
        }
        local.jiege.hook.common.Log.i(TAG, label + " " + width + "x" + height
            + " radius " + radius + "px alpha " + String.format(java.util.Locale.US, "%.2f", alpha)
            + " on half layer, " + (System.currentTimeMillis() - started) + " ms (blur "
            + (blurred - started) + " ms)");
        return true;
    }

    /** The frame at half size, as pixels; the scaled copy is released immediately. */
    private static int[] downscale(Bitmap bitmap, int width, int height) {
        Bitmap small = null;
        try {
            small = Bitmap.createScaledBitmap(bitmap, width, height, true);
            if (small == null) return null;
            int[] pixels = new int[width * height];
            small.getPixels(pixels, 0, width, 0, 0, width, height);
            return pixels;
        } catch (Throwable error) {
            local.jiege.hook.common.Log.e(TAG, "downscale failed", error);
            return null;
        } finally {
            if (small != null && small != bitmap) small.recycle();
        }
    }

    /** Bilinear reads from the half-size layer, with the weights worked out once up front. */
    private static final class Sample {
        private final int[] pixels;
        private final int width;
        private final int[] x0;
        private final int[] x1;
        private final float[] fx;
        private final int[] y0;
        private final int[] y1;
        private final float[] fy;

        Sample(int[] pixels, int width, int height, int fullWidth, int fullHeight) {
            this.pixels = pixels;
            this.width = width;
            this.x0 = new int[fullWidth];
            this.x1 = new int[fullWidth];
            this.fx = new float[fullWidth];
            for (int x = 0; x < fullWidth; x++) {
                float sx = (x + 0.5f) * width / fullWidth - 0.5f;
                int base = (int) Math.floor(sx);
                fx[x] = sx - base;
                x0[x] = clamp(base, width);
                x1[x] = clamp(base + 1, width);
            }
            this.y0 = new int[fullHeight];
            this.y1 = new int[fullHeight];
            this.fy = new float[fullHeight];
            for (int y = 0; y < fullHeight; y++) {
                float sy = (y + 0.5f) * height / fullHeight - 0.5f;
                int base = (int) Math.floor(sy);
                fy[y] = sy - base;
                y0[y] = clamp(base, height);
                y1[y] = clamp(base + 1, height);
            }
        }

        /** The blurred colour at full-size pixel (x, y). */
        int at(int x, int y) {
            int rowTop = y0[y] * width;
            int rowBottom = y1[y] * width;
            int top = mix(pixels[rowTop + x0[x]], pixels[rowTop + x1[x]], fx[x]);
            int bottom = mix(pixels[rowBottom + x0[x]], pixels[rowBottom + x1[x]], fx[x]);
            return mix(top, bottom, fy[y]);
        }

        private static int mix(int a, int b, float t) {
            if (t <= 0f) return a;
            if (t >= 1f) return b;
            int r = (int) (((a >> 16) & 0xFF) + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * t);
            int g = (int) (((a >> 8) & 0xFF) + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * t);
            int bl = (int) ((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
            return 0xFF000000 | (r << 16) | (g << 8) | bl;
        }

        private static int clamp(int value, int limit) {
            return value < 0 ? 0 : (value >= limit ? limit - 1 : value);
        }
    }

    private static int blend(int base, int over, float alpha) {
        if (alpha <= 0f) return base;
        if (alpha >= 0.999f) return over;
        float keep = 1f - alpha;
        int r = (int) (((base >> 16) & 0xFF) * keep + ((over >> 16) & 0xFF) * alpha);
        int g = (int) (((base >> 8) & 0xFF) * keep + ((over >> 8) & 0xFF) * alpha);
        int b = (int) ((base & 0xFF) * keep + (over & 0xFF) * alpha);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** Alternating box passes, which is a gaussian to the eye and O(n) per sweep. */
    private static void blur(int[] pixels, int width, int height, int radius) {
        int[] swap = new int[pixels.length];
        int window = radius * 2 + 1;
        for (int pass = 0; pass < PASSES; pass++) {
            if (pass % 2 == 0) horizontal(pixels, swap, width, height, radius, window);
            else vertical(swap, pixels, width, height, radius, window);
        }
        if (PASSES % 2 == 1) {
            System.arraycopy(swap, 0, pixels, 0, pixels.length);
        }
    }

    private static void horizontal(int[] src, int[] dst, int width, int height, int radius, int window) {
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int sumR = 0, sumG = 0, sumB = 0;
            for (int x = -radius; x <= radius; x++) {
                int p = src[row + clamp(x, width)];
                sumR += (p >> 16) & 0xFF;
                sumG += (p >> 8) & 0xFF;
                sumB += p & 0xFF;
            }
            for (int x = 0; x < width; x++) {
                dst[row + x] = 0xFF000000 | ((sumR / window) << 16) | ((sumG / window) << 8) | (sumB / window);
                int add = src[row + clamp(x + radius + 1, width)];
                int drop = src[row + clamp(x - radius, width)];
                sumR += ((add >> 16) & 0xFF) - ((drop >> 16) & 0xFF);
                sumG += ((add >> 8) & 0xFF) - ((drop >> 8) & 0xFF);
                sumB += (add & 0xFF) - (drop & 0xFF);
            }
        }
    }

    private static void vertical(int[] src, int[] dst, int width, int height, int radius, int window) {
        for (int x = 0; x < width; x++) {
            int sumR = 0, sumG = 0, sumB = 0;
            for (int y = -radius; y <= radius; y++) {
                int p = src[clamp(y, height) * width + x];
                sumR += (p >> 16) & 0xFF;
                sumG += (p >> 8) & 0xFF;
                sumB += p & 0xFF;
            }
            for (int y = 0; y < height; y++) {
                dst[y * width + x] = 0xFF000000 | ((sumR / window) << 16) | ((sumG / window) << 8) | (sumB / window);
                int add = src[clamp(y + radius + 1, height) * width + x];
                int drop = src[clamp(y - radius, height) * width + x];
                sumR += ((add >> 16) & 0xFF) - ((drop >> 16) & 0xFF);
                sumG += ((add >> 8) & 0xFF) - ((drop >> 8) & 0xFF);
                sumB += (add & 0xFF) - (drop & 0xFF);
            }
        }
    }

    private static int clamp(int value, int limit) {
        return value < 0 ? 0 : (value >= limit ? limit - 1 : value);
    }
}
