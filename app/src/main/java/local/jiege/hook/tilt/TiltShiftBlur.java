package local.jiege.hook.tilt;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * The tilt-shift look, applied to a saved still: a sharp band across the picture, everything outside
 * it softening into a bokeh.
 *
 * <p>This camera has no capture-side tilt-shift engine to lean on. {@code libAlgoInterface.so}
 * reaches for {@code libCaptureBokeh.so} when the tilt-shift node runs, and this build does not ship
 * that library at all - which is why the mode's preview blurs (it goes through {@code libBokehPre})
 * while the photo came out sharp. So the blur is made here instead, from the same three numbers the
 * preview uses: where the band sits, how thick it is, and how hard it blurs.
 *
 * <p>Shape: the band is a stripe through {@code centre} perpendicular to {@code angle}. The mask is
 * flat inside {@code half} (measured in fractions of the short side, so a 3:4 and a 9:16 frame look
 * alike) and climbs smoothly to full blur over {@code feather} beyond it.
 *
 * <p>Cost: the blur itself runs on a half-size copy - a bokeh disc carries no high frequency, so half
 * resolution is invisible here - while the blend stays at full resolution so the sharp band keeps
 * every bit of detail. The blurred layer is sampled bilinearly per pixel, which is why the whole
 * frame can be processed with two int arrays instead of four.
 */
final class TiltShiftBlur {
    private static final String TAG = "TiltShift";

    /**
     * Box passes chained into a gaussian. Three is the usual minimum, but at a 15 px radius the
     * quadratic kernel still shows as a doubled edge in the bokeh; four passes cost one more sweep
     * and read as a soft disc.
     */
    private static final int PASSES = 4;

    private TiltShiftBlur() {}

    /** Where the band is and how it softens; all lengths are fractions of the short side. */
    static final class Shape {
        float cx = 0.5f;
        float cy = 0.5f;
        /** Half height of the sharp stripe. */
        float half = 0.10f;
        /** How far past the stripe the blur takes to reach full strength. */
        float feather = 0.14f;
        /** Rotation of the stripe, radians; 0 is a horizontal band. */
        float angle = 0f;
        /** Blur strength, 0 turns the whole thing off. */
        float strength = 1f;

        @Override public String toString() {
            return "centre " + round(cx) + "," + round(cy) + " half " + round(half)
                + " feather " + round(feather) + " angle " + Math.round(Math.toDegrees(angle))
                + "° strength " + round(strength);
        }

        private static String round(float value) {
            return String.format(java.util.Locale.US, "%.3f", value);
        }
    }

    /**
     * Blurs {@code bitmap} in place. Returns false when nothing was touched (no strength, or a frame
     * too small to have a band).
     */
    static boolean apply(Bitmap bitmap, Shape shape) {
        if (bitmap == null || shape == null || shape.strength <= 0.01f) return false;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width < 64 || height < 64) return false;
        int shortSide = Math.min(width, height);

        int halfWidth = Math.max(1, width / 2);
        int halfHeight = Math.max(1, height / 2);
        long started = System.currentTimeMillis();
        int[] small = downscale(bitmap, halfWidth, halfHeight);
        if (small == null) return false;

        // sigma is given for the full-size frame; the layer it runs on is half that
        float sigma = 0.011f * shortSide * shape.strength / 2f;
        int radius = Math.max(1, Math.round(sigma));
        blur(small, halfWidth, halfHeight, radius);
        long blurred = System.currentTimeMillis();

        float sin = (float) Math.sin(shape.angle);
        float cos = (float) Math.cos(shape.angle);
        float bandEdge = shape.half;
        float bandEnd = shape.half + Math.max(0.001f, shape.feather);
        float centreX = shape.cx * width;
        float centreY = shape.cy * height;

        Sample sample = new Sample(small, halfWidth, halfHeight, width, height);
        int[] row = new int[width];
        int touched = 0;
        for (int y = 0; y < height; y++) {
            // distance from the band axis, before the per-pixel part
            float base = (y - centreY) * cos - centreX * sin;
            boolean any = false;
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                float distance = Math.abs(base + x * sin) / shortSide;
                if (distance <= bandEdge) continue;
                float alpha = smoothstep(bandEdge, bandEnd, distance);
                // push the ramp up: a long linear blend leaves a ghost of sharp detail on top of
                // the bokeh, which reads as a double exposure rather than as depth
                alpha = (float) Math.sqrt(alpha);
                row[x] = blend(row[x], sample.at(x, y), alpha);
                any = true;
            }
            if (any) {
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
                touched++;
            }
        }
        local.jiege.hook.common.Log.i(TAG, "blur " + width + "x" + height + " " + shape
            + " radius " + radius + "px on half layer, " + touched + "/" + height + " rows in "
            + (System.currentTimeMillis() - started) + " ms (blur layer " + (blurred - started) + " ms)");
        return touched > 0;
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
        if (alpha >= 0.999f) return over;
        float keep = 1f - alpha;
        int r = (int) (((base >> 16) & 0xFF) * keep + ((over >> 16) & 0xFF) * alpha);
        int g = (int) (((base >> 8) & 0xFF) * keep + ((over >> 8) & 0xFF) * alpha);
        int b = (int) ((base & 0xFF) * keep + (over & 0xFF) * alpha);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = (x - edge0) / (edge1 - edge0);
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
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
            // odd number of passes: the last one wrote into swap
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
