package local.jiege.hook.filllight;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;

import local.jiege.hook.common.JpegExif;
import local.jiege.hook.common.Log;

/**
 * Local face-aware fill light for the saved still.
 *
 * <p>The gallery's AI 人像补光 turned out to be a cloud round trip (upload the photo, poll,
 * download a re-rendered image), which a camera cannot afford on the capture path. This engine
 * does the classical part of it locally: find the skin-tone region (the face), measure how much
 * darker it sits than the scene, and lift the face's shadows with a soft radial falloff -- the
 * same decision a photographer makes when they add fill light, executed on the actual frame.
 *
 * <p>The face region comes from the still itself (YCbCr skin mask on a downsampled scan), so no
 * preview-to-still coordinate mapping is involved; the preview probe ({@link FillLightFaces})
 * only decides whether a face is plausible at all, which keeps wooden furniture and beige walls
 * from triggering the lift.
 */
final class FillLightEngine {
    private static final String TAG = "FillLight";

    /** Same guard as MasterStill: a 50 MP frame would need a 200 MB int[]. */
    private static final int MAX_PIXELS = 25_000_000;
    /** Fewer skin samples than this fraction of the scan means no plausible face. */
    private static final float MIN_SKIN_RATIO = 0.006f;
    /** Below this deficit the face is already lit; filling would only add noise. */
    private static final float MIN_DEFICIT = 0.06f;
    /** Face target: the scene's brightness plus a fill increment, clamped to a natural range. */
    private static final float TARGET_MIN = 0.45f, TARGET_MAX = 0.58f, TARGET_SCENE_OFFSET = 0.10f;
    /** Gain cap so a mis-measured face never gets a flash blow-out. */
    private static final float MAX_GAIN = 2.0f;

    private FillLightEngine() {}

    /** The re-encoded JPEG with the fill applied, or null when nothing should change. */
    static byte[] render(byte[] jpeg, float strength) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inMutable = true;
        Bitmap source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (source == null) return null;
        if (!source.isMutable()) {
            Bitmap copy = source.copy(Bitmap.Config.ARGB_8888, true);
            source.recycle();
            source = copy;
            if (source == null) return null;
        }
        try {
            int width = source.getWidth();
            int height = source.getHeight();
            Log.i(TAG, "still " + width + "x" + height);
            if ((long) width * height > MAX_PIXELS) {
                Log.i(TAG, "frame too large for fill light: " + width + "x" + height);
                return null;
            }
            long started = System.currentTimeMillis();
            int[] pixels = new int[width * height];
            source.getPixels(pixels, 0, width, 0, 0, width, height);
            float lift = analyseAndMap(pixels, width, height, strength);
            if (lift <= 0f) return null;
            source.setPixels(pixels, 0, width, 0, 0, width, height);
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
            if (!source.compress(Bitmap.CompressFormat.JPEG, 96, out)) return null;
            Log.i(TAG, "fill applied lift=" + String.format("%.2f", lift) + " in "
                    + (System.currentTimeMillis() - started) + " ms");
            return JpegExif.splice(jpeg, out.toByteArray());
        } finally {
            source.recycle();
        }
    }

    /**
     * Measures the scene and the skin region on a coarse scan, then maps the lift per pixel.
     * Returns the applied fill amount (0 when the face does not need light).
     */
    private static float analyseAndMap(int[] pixels, int width, int height, float strength) {
        // Scan step keeps the analysis around 160k samples regardless of resolution.
        int step = Math.max(2, Math.round(Math.min(width, height) / 400f));
        int samples = 0, skinSamples = 0;
        float sceneLumaSum = 0f;
        float faceLumaSum = 0f;
        double sx = 0, sy = 0;
        double minSx = 1e18, maxSx = -1e18, minSy = 1e18, maxSy = -1e18;
        for (int y = 0; y < height; y += step) {
            int row = y * width;
            for (int x = 0; x < width; x += step) {
                int p = pixels[row + x];
                int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                float luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f;
                sceneLumaSum += luma;
                samples++;
                if (isSkin(r, g, b)) {
                    skinSamples++;
                    faceLumaSum += luma;
                    sx += x; sy += y;
                    if (x < minSx) minSx = x;
                    if (x > maxSx) maxSx = x;
                    if (y < minSy) minSy = y;
                    if (y > maxSy) maxSy = y;
                }
            }
        }
        if (samples == 0 || skinSamples < Math.max(8, samples * MIN_SKIN_RATIO)) {
            Log.i(TAG, "no face region (skin " + skinSamples + "/" + samples + ")");
            return 0f;
        }
        float sceneLuma = sceneLumaSum / samples;
        float faceLuma = faceLumaSum / skinSamples;
        float target = Math.min(TARGET_MAX, Math.max(TARGET_MIN, sceneLuma + TARGET_SCENE_OFFSET));
        float deficit = target - faceLuma;
        if (deficit < MIN_DEFICIT) {
            Log.i(TAG, "face already lit (face=" + String.format("%.2f", faceLuma)
                    + " scene=" + String.format("%.2f", sceneLuma) + ")");
            return 0f;
        }
        float amount = Math.min(deficit, 0.34f) * strength;

        // Face centre and radius from the skin spread; the falloff spans a bit past it so the
        // jaw and hair edge do not show a seam.
        float cx = (float) (sx / skinSamples);
        float cy = (float) (sy / skinSamples);
        float spreadX = (float) Math.max((maxSx - minSx) / 2f, width * 0.06f);
        float spreadY = (float) Math.max((maxSy - minSy) / 2f, height * 0.06f);
        float radius = Math.max(spreadX, spreadY) * 1.35f;
        float outer = radius * 1.9f;

        int skin = skinSamples, total = samples;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            float dy = (y - cy) / outer;
            for (int x = 0; x < width; x++) {
                float dx = (x - cx) / outer;
                float d2 = dx * dx + dy * dy;
                float w;
                if (d2 >= 1f) continue;
                float d = (float) Math.sqrt(d2);
                float rel = d * outer / radius;
                if (rel <= 1f) {
                    w = 1f;
                } else {
                    // Smooth falloff from the face edge outwards.
                    float t = 1f - (rel - 1f) / (outer / radius - 1f);
                    w = t * t * (3f - 2f * t);
                }
                int p = pixels[row + x];
                int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                float luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f;
                // Shadows take the lift, highlights stay; keeps skin from blowing out.
                float shadow = (float) Math.pow(1f - luma, 1.6f);
                float gain = 1f + amount * w * shadow * 1.35f;
                if (gain > MAX_GAIN) gain = MAX_GAIN;
                int nr = clamp(r * gain), ng = clamp(g * gain), nb = clamp(b * gain);
                pixels[row + x] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
            }
        }
        Log.i(TAG, "fill measured face=" + String.format("%.2f", faceLuma)
                + " scene=" + String.format("%.2f", sceneLuma)
                + " skin=" + skin + "/" + total);
        return amount;
    }

    /** Classic YCbCr skin rule with a luminance floor; rejects the very dark and the grey. */
    private static boolean isSkin(int r, int g, int b) {
        int y = (r * 77 + g * 151 + b * 28) >> 8;
        if (y < 40 || y > 250) return false;
        int cb = 128 + ((-r * 43 - g * 85 + b * 128) >> 8);
        int cr = 128 + ((r * 128 - g * 107 - b * 21) >> 8);
        return cb >= 77 && cb <= 127 && cr >= 133 && cr <= 173;
    }

    private static int clamp(float v) {
        return v < 0f ? 0 : (v > 255f ? 255 : Math.round(v));
    }
}
