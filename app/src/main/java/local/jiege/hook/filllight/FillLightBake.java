package local.jiege.hook.filllight;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import local.jiege.hook.common.Log;

/**
 * Puts the cloud's lighting back onto the photo the camera actually saved.
 *
 * <p>The cloud answers with a whole re-rendered portrait, at whatever size it was handed (a couple of
 * megapixels), and it is generative: it repaints the face, drops glasses, smooths skin. None of that
 * belongs in a 32 MP photo whose detail is already there. So the answer is only used as a
 * <em>lighting</em> measurement: both pictures are reduced to a coarse grid, the per-cell luma ratio
 * is the gain, and that gain is multiplied onto the saved photo's pixels. Structure, colour and
 * resolution stay the camera's; only the light changes.
 *
 * <p>The camera writes the photo a second or two after the shutter while the cloud needs five to
 * seven, so this runs afterwards: the file is located by time, re-encoded and written back over
 * itself, with every header segment of the original - Exif, XMP, ICC and the vendor blocks - copied
 * across untouched.
 */
final class FillLightBake {
    private static final String TAG = "FillLightBake";
    /** Where the camera puts stills. */
    private static final String DIR = "/sdcard/DCIM/Camera";
    /** The long side of the grid both pictures are reduced to. */
    private static final int GRID = 64;
    /** A fill light brightens; anything past this is the cloud having redrawn the scene. */
    private static final float MAX_GAIN = 2.2f;
    /** Never darken: the cloud sometimes renders the whole frame a touch darker. */
    private static final float MIN_GAIN = 1.0f;
    /** Cell values below this are too dark to divide by. */
    private static final float FLOOR = 8f;
    /**
     * A peak gain under this is the cloud agreeing with the camera; rewriting the file would then
     * only cost quality, so it is left untouched.
     */
    private static final float MIN_PEAK = 1.03f;
    /** JPEG quality for the rewritten photo: q95 measurably softens 32 MP detail, q97 does not. */
    private static final int QUALITY = 97;
    /** Below this the saved still and the uploaded frame are not the same picture. */
    private static final float MATCH = 0.90f;
    /** The still lands before this junction runs, so the search window opens this far back. */
    private static final long SLACK_MS = 6000L;

    private FillLightBake() {}

    /** The last file written, so a second request for the same shutter does not double the gain. */
    private static String bakedName;
    private static long bakedAt;

    /**
     * Applies the answer's lighting to the photo saved after {@code since}. Blocking and heavy -
     * runs on the fill thread, never on the camera's.
     */
    static void bake(Context context, byte[] sent, byte[] answer, long since) {
        if (sent == null || answer == null) return;
        try {
            File photo = newest(since, true);
            if (photo == null) {
                Log.i(TAG, "no photo saved after " + since);
                return;
            }
            // One shutter produces two of these requests; the second must not bake the same file again.
            synchronized (FillLightBake.class) {
                if (photo.getName().equals(bakedName) && System.currentTimeMillis() - bakedAt < 30_000L) {
                    Log.i(TAG, photo.getName() + " already baked");
                    return;
                }
            }
            Gain gain = gain(sent, answer);
            if (gain == null) {
                Log.i(TAG, "no gain from the answer");
                return;
            }
            if (gain.peak() < MIN_PEAK) {
                Log.i(TAG, "peak gain " + gain.max() + " is under " + MIN_PEAK + ", keeping "
                    + photo.getName() + " untouched");
                return;
            }
            if (!aligns(photo, sent, gain)) return;
            long start = System.currentTimeMillis();
            byte[] baked = render(photo, gain);
            if (baked == null) {
                Log.i(TAG, "render failed for " + photo.getName());
                return;
            }
            if (debug()) backup(photo);
            try (OutputStream out = new FileOutputStream(photo)) {
                out.write(baked);
            }
            synchronized (FillLightBake.class) {
                bakedName = photo.getName();
                bakedAt = System.currentTimeMillis();
            }
            MediaScannerConnection.scanFile(context, new String[]{photo.getAbsolutePath()},
                new String[]{"image/jpeg"}, null);
            Log.i(TAG, "baked " + photo.getName() + " " + baked.length + " B in "
                + (System.currentTimeMillis() - start) + " ms, peak gain " + gain.max());
        } catch (Throwable error) {
            Log.e(TAG, "bake failed", error);
        }
    }

    /**
     * Whether the still this shutter produced has already been relit, so the camera asking for a
     * second fill of the same photo does not cost another cloud call.
     */
    static boolean alreadyRelit(long now) {
        File photo = newest(now, false);
        synchronized (FillLightBake.class) {
            return photo != null && photo.getName().equals(bakedName) && now - bakedAt < 60_000L;
        }
    }

    /** The newest still written after the shutter; the camera names them IMG<date>.jpg. */
    private static File newest(long since, boolean verbose) {
        File dir = new File(DIR);
        File[] files = dir.listFiles();
        if (files == null) {
            Log.i(TAG, "cannot list " + DIR);
            return null;
        }
        File best = null;
        File newest = null;
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith("IMG") || !name.endsWith(".jpg")) continue;
            if (file.length() < 2 * 1024 * 1024) continue;
            if (newest == null || file.lastModified() > newest.lastModified()) newest = file;
            // The camera writes the still a moment before this junction runs, so the window opens
            // backwards: everything from a few seconds before the request is a candidate.
            if (file.lastModified() < since - SLACK_MS) continue;
            if (best == null || file.lastModified() > best.lastModified()) best = file;
        }
        if (best == null && verbose) {
            Log.i(TAG, "no candidate in " + DIR + " (" + files.length + " files, newest "
                + (newest == null ? "-" : newest.getName() + " at " + newest.lastModified())
                + ", wanted >= " + (since - SLACK_MS) + ")");
        }
        return best;
    }

    /** Per-cell luma ratio answer/sent, smoothed and clamped to [MIN_GAIN, MAX_GAIN]. */
    private static Gain gain(byte[] sent, byte[] answer) {
        float[][] a = luma(sent);
        float[][] b = luma(answer);
        if (a == null || b == null) return null;
        if (a.length != b.length || a[0].length != b[0].length) return null;
        int gh = a.length;
        int gw = a[0].length;
        float[] out = new float[gw * gh];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                float from = a[y][x];
                float to = b[y][x];
                if (from < FLOOR || to < FLOOR) {
                    out[y * gw + x] = 1f;
                    continue;
                }
                out[y * gw + x] = Math.max(MIN_GAIN, Math.min(MAX_GAIN, to / from));
            }
        }
        return new Gain(gw, gh, blur(out, gw, gh));
    }

    /**
     * Checks that the file about to be rewritten really is the frame that was sent to the cloud, and
     * turns the gain around if the still is stored mirrored against it. A previous photo picked up by
     * mistake, or a front-camera still that does not share the upload's orientation, would otherwise
     * get its lighting brightened in the wrong places. Returns false when the frame cannot be matched.
     */
    private static boolean aligns(File photo, byte[] sent, Gain gain) {
        float[][] a = luma(sent);
        float[][] b = luma(photo, GRID);
        if (a == null || b == null) return true; // nothing to compare against, trust the file search
        if (a.length != b.length || a[0].length != b[0].length) return true;
        float direct = correlation(a, b);
        if (direct >= MATCH) return true;
        float mirrored = correlation(a, mirror(b));
        if (mirrored > direct && mirrored >= MATCH) {
            gain.flip();
            Log.i(TAG, "still is mirrored against the upload, gain flipped (corr "
                + fmt(direct) + " vs " + fmt(mirrored) + ")");
            return true;
        }
        Log.i(TAG, "still does not match the upload (corr " + fmt(direct) + " / mirrored "
            + fmt(mirrored) + "), leaving " + photo.getName() + " alone");
        return false;
    }

    /** Pearson correlation of two equally sized luma grids; 1.0 when one is the other's copy. */
    private static float correlation(float[][] a, float[][] b) {
        int h = a.length;
        int w = a[0].length;
        int n = w * h;
        double sa = 0;
        double sb = 0;
        double saa = 0;
        double sbb = 0;
        double sab = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double va = a[y][x];
                double vb = b[y][x];
                sa += va;
                sb += vb;
                saa += va * va;
                sbb += vb * vb;
                sab += va * vb;
            }
        }
        double ma = sa / n;
        double mb = sb / n;
        double va = saa / n - ma * ma;
        double vb = sbb / n - mb * mb;
        if (va <= 1e-6 || vb <= 1e-6) return 0f;
        return (float) ((sab / n - ma * mb) / Math.sqrt(va * vb));
    }

    /** Left-right mirror of a grid. */
    private static float[][] mirror(float[][] grid) {
        int h = grid.length;
        int w = grid[0].length;
        float[][] out = new float[h][w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) out[y][x] = grid[y][w - 1 - x];
        }
        return out;
    }

    private static String fmt(float value) {
        return String.format(java.util.Locale.US, "%.2f", value);
    }

    /** A luma grid for one picture, GRID on the long side. */
    private static float[][] luma(byte[] jpeg) {
        Bitmap small = decode(jpeg, GRID);
        if (small == null) return null;
        try {
            return grid(small);
        } finally {
            small.recycle();
        }
    }

    /** Luma of every pixel of a small bitmap, row major. */
    private static float[][] grid(Bitmap small) {
        int w = small.getWidth();
        int h = small.getHeight();
        float[][] out = new float[h][w];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            small.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int c = row[x];
                out[y][x] = 0.299f * ((c >> 16) & 0xFF)
                    + 0.587f * ((c >> 8) & 0xFF) + 0.114f * (c & 0xFF);
            }
        }
        return out;
    }

    /** 3x3 box blur, so a cell border never shows up as a step across a face. */
    private static float[] blur(float[] grid, int gw, int gh) {
        float[] out = new float[grid.length];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                float sum = 0f;
                int n = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= gh) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= gw) continue;
                        sum += grid[yy * gw + xx];
                        n++;
                    }
                }
                out[y * gw + x] = sum / n;
            }
        }
        return out;
    }

    /** Decodes the saved photo, multiplies the gain in, re-encodes, keeps the original metadata. */
    private static byte[] render(File photo, Gain gain) {
        Bitmap full = null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            // decoded bitmaps are immutable and setPixels() would throw
            options.inMutable = true;
            full = BitmapFactory.decodeFile(photo.getAbsolutePath(), options);
            if (full == null) return null;
            applyGain(full, gain);
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024 * 1024);
            if (!full.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) return null;
            byte[] encoded = out.toByteArray();
            Meta meta = metadata(photo);
            if (meta == null) return encoded;
            Log.i(TAG, "keeping " + meta.count + " metadata segments, " + meta.bytes.length + " B");
            byte[] result = splice(meta.bytes, encoded);
            // this byte array is about to replace a photo, so it gets checked before it is written
            if (!verify(result, full.getWidth(), full.getHeight())) return null;
            return result;
        } catch (Throwable error) {
            Log.e(TAG, "render failed", error);
            return null;
        } finally {
            if (full != null) full.recycle();
        }
    }

    /** Multiplies every pixel by the bilinear-interpolated gain at its position. */
    private static void applyGain(Bitmap bitmap, Gain gain) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            float gy = (float) y / Math.max(1, h - 1) * (gain.h - 1);
            int y0 = (int) gy;
            int y1 = Math.min(gain.h - 1, y0 + 1);
            float fy = gy - y0;
            bitmap.getPixels(row, 0, w, 0, y, w, 1);
            boolean touched = false;
            for (int x = 0; x < w; x++) {
                float gx = (float) x / Math.max(1, w - 1) * (gain.w - 1);
                int x0 = (int) gx;
                int x1 = Math.min(gain.w - 1, x0 + 1);
                float fx = gx - x0;
                float g00 = gain.v[y0 * gain.w + x0];
                float g10 = gain.v[y0 * gain.w + x1];
                float g01 = gain.v[y1 * gain.w + x0];
                float g11 = gain.v[y1 * gain.w + x1];
                float top = g00 + (g10 - g00) * fx;
                float bottom = g01 + (g11 - g01) * fx;
                float g = top + (bottom - top) * fy;
                if (g <= 1.0001f) continue;
                int c = row[x];
                int r = Math.min(255, (int) (((c >> 16) & 0xFF) * g));
                int gg = Math.min(255, (int) (((c >> 8) & 0xFF) * g));
                int b = Math.min(255, (int) ((c & 0xFF) * g));
                row[x] = (c & 0xFF000000) | (r << 16) | (gg << 8) | b;
                touched = true;
            }
            if (touched) bitmap.setPixels(row, 0, w, 0, y, w, 1);
        }
    }

    /**
     * Every marker segment the camera put in front of the image data - Exif, XMP, the ICC profile,
     * and the vendor blocks (OPPO writes two APP4 "QTI Debug Metadata" segments, and a live photo
     * hangs its multi-picture MPF block on APP2). Null if the file carries none.
     */
    private static Meta metadata(File photo) {
        // headers live at the front: 4 MB is far more than the ~90 KB this camera writes
        byte[] data = new byte[(int) Math.min(photo.length(), 4 * 1024 * 1024)];
        try (java.io.FileInputStream in = new java.io.FileInputStream(photo)) {
            int read = 0;
            while (read < data.length) {
                int got = in.read(data, read, data.length - read);
                if (got <= 0) break;
                read += got;
            }
            if (read < 8) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
            int count = 0;
            int at = 2;
            while (at + 4 <= read && (data[at] & 0xFF) == 0xFF) {
                int marker = data[at + 1] & 0xFF;
                if (marker == 0xDA) break;
                if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    at += 2;
                    continue;
                }
                int length = ((data[at + 2] & 0xFF) << 8) | (data[at + 3] & 0xFF);
                if (length < 2) break;
                int end = Math.min(read, at + 2 + length);
                if ((marker >= 0xE0 && marker <= 0xEF) || marker == 0xFE) {
                    out.write(data, at, end - at);
                    count++;
                }
                at += 2 + length;
            }
            if (count == 0) return null;
            return new Meta(count, out.toByteArray());
        } catch (Throwable error) {
            Log.e(TAG, "metadata read failed", error);
            return null;
        }
    }

    /** Ours, with the camera's metadata segments re-emitted right behind SOI. */
    private static byte[] splice(byte[] meta, byte[] jpeg) {
        try {
            int at = imageData(jpeg);
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length + meta.length);
            out.write(jpeg, 0, 2);
            out.write(meta, 0, meta.length);
            out.write(jpeg, at, jpeg.length - at);
            return out.toByteArray();
        } catch (Throwable error) {
            Log.e(TAG, "splice failed", error);
            return jpeg;
        }
    }

    /**
     * Offset of the first marker that is not a header segment - the encoder's own JFIF/ICC blocks are
     * dropped by starting here, so the photo does not end up with two Exif blocks and two profiles.
     * Everything from that point on (quantisation tables, frame header, Huffman tables, scan) is the
     * picture itself and must be kept, or the file will not even decode.
     */
    private static int imageData(byte[] jpeg) {
        int at = 2;
        while (at + 4 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            boolean header = (marker >= 0xE0 && marker <= 0xEF) || marker == 0xFE
                || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7) || marker == 0xD8;
            if (!header) break;
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) break;
            at += 2 + length;
        }
        return Math.min(at, jpeg.length);
    }

    /**
     * A last look at the bytes before they replace a photo. The frame header and the quantisation
     * tables have to still be in front of the scan and the file has to end in an end-of-image mark;
     * a splice that cut one of them would leave a file no decoder can open.
     */
    private static boolean verify(byte[] jpeg, int width, int height) {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
        if (probe.outWidth != width || probe.outHeight != height) {
            Log.i(TAG, "verify: bounds " + probe.outWidth + "x" + probe.outHeight
                + ", wanted " + width + "x" + height);
            return false;
        }
        boolean tables = false;
        boolean frame = false;
        int at = 2;
        while (at + 4 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) break;
            if (marker == 0xDB) tables = true;
            // SOF0..SOF15, but not DHT (C4), JPG (C8) or DAC (CC)
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                frame = true;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) break;
            at += 2 + length;
        }
        boolean eoi = jpeg.length > 4 && (jpeg[jpeg.length - 2] & 0xFF) == 0xFF
            && (jpeg[jpeg.length - 1] & 0xFF) == 0xD9;
        if (!tables || !frame || !eoi) {
            Log.i(TAG, "verify: tables=" + tables + " frame=" + frame + " eoi=" + eoi);
            return false;
        }
        return true;
    }

    /** Only with persist.omnicam.filldebug=1: keeps the untouched file next to it. */
    private static void backup(File photo) {
        try {
            File dir = new File("/sdcard/DCIM/omnicam_fill");
            if (!dir.exists() && !dir.mkdirs()) return;
            File target = new File(dir, photo.getName());
            try (java.io.FileInputStream in = new java.io.FileInputStream(photo);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
        } catch (Throwable error) {
            Log.e(TAG, "backup failed", error);
        }
    }

    /** A luma grid for a file on disk, GRID on the long side. */
    private static float[][] luma(File photo, int longSide) {
        Bitmap small = null;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(photo.getAbsolutePath(), probe);
            if (probe.outWidth <= 0 || probe.outHeight <= 0) return null;
            int sample = 1;
            int longest = Math.max(probe.outWidth, probe.outHeight);
            while (longest / (sample * 2) >= longSide) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            small = BitmapFactory.decodeFile(photo.getAbsolutePath(), options);
            return grid(small);
        } catch (Throwable error) {
            Log.e(TAG, "grid decode failed", error);
            return null;
        } finally {
            if (small != null) small.recycle();
        }
    }

    private static Bitmap decode(byte[] jpeg, int longSide) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
            int sample = 1;
            int longest = Math.max(probe.outWidth, probe.outHeight);
            while (longest / (sample * 2) >= longSide) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        } catch (Throwable error) {
            Log.e(TAG, "decode failed", error);
            return null;
        }
    }

    private static boolean debug() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, "persist.omnicam.filldebug", "0");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return false;
        }
    }

    /** The marker segments of the original file, ready to be written back verbatim. */
    private static final class Meta {
        final int count;
        final byte[] bytes;

        Meta(int count, byte[] bytes) {
            this.count = count;
            this.bytes = bytes;
        }
    }

    /** The gain field: {@code w} x {@code h} cells, row major. */
    private static final class Gain {
        final int w;
        final int h;
        final float[] v;

        Gain(int w, int h, float[] v) {
            this.w = w;
            this.h = h;
            this.v = v;
        }

        float peak() {
            float best = 0f;
            for (float value : v) best = Math.max(best, value);
            return best;
        }

        /** Turns the field around for a still stored mirrored against the uploaded frame. */
        void flip() {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w / 2; x++) {
                    int a = y * w + x;
                    int b = y * w + (w - 1 - x);
                    float tmp = v[a];
                    v[a] = v[b];
                    v[b] = tmp;
                }
            }
        }

        String max() {
            return String.format(java.util.Locale.US, "%.2f", peak());
        }
    }
}
