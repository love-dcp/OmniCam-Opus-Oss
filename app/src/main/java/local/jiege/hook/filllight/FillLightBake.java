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
 * seven, so this runs afterwards on the exact file the save queue named: it is re-encoded and written
 * back over itself, with every header segment of the original - Exif, XMP, ICC and the vendor blocks
 * - copied across untouched, and the pictures stored behind the still re-attached at shifted offsets.
 */
final class FillLightBake {
    private static final String TAG = "FillLightBake";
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
    /**
     * How long a filled photo is kept under watch for the camera's own full size write.
     *
     * <p>This is not how long the fill takes. The photo is lit a few seconds after the shutter -
     * a 5 to 9 s cloud round trip and a 2 s rewrite - and the watch only exists because the camera
     * may put a second, larger copy over the same name afterwards: a portrait still lands as a
     * 12 MP draft within a second and the 32 MP one follows anywhere from ten seconds to three
     * minutes later while the photo queue drains. Until then the watched photo already has its
     * lighting; all the watch does is stat it every couple of seconds and put the lighting back
     * if the camera overwrote it.
     *
     * <p>Four minutes, against a worst case of three that three clean runs ever showed. It was ten
     * earlier, which cost nothing to run but read as "the fill takes ten minutes", so it is now
     * sized to the measurement rather than padded.
     */
    private static final long WATCH_MS = 4 * 60 * 1000L;
    /** A stat every two seconds is enough to notice a write that takes minutes. */
    private static final long WATCH_POLL_MS = 2_000L;
    /** A size has to hold still this long before it counts as the camera being done with it. */
    private static final long WATCH_QUIET_MS = 1_200L;
    /** Rewrites allowed per photo: the draft, the full one, and one for an hdr merge after it. */
    private static final int WATCH_REPAIRS = 3;
    /** Below this the saved still and the uploaded frame are not the same picture. */
    private static final float MATCH = 0.90f;

    private FillLightBake() {}

    /**
     * Applies the answer's lighting to exactly this photo. Blocking and heavy - runs on the fill
     * thread, never on the camera's.
     */
    static void bake(Context context, byte[] sent, byte[] answer, File photo) {
        if (sent == null || answer == null || photo == null || !photo.isFile()) return;
        try {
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
            long written = apply(context, photo, sent, gain);
            // The camera posts a 12 MP draft under the final name and writes the 32 MP picture over
            // it seconds to minutes later. Filling the draft alone would be undone by that write,
            // so the photo stays registered and the lighting is put back whenever the file changes
            // underneath. None of this delays the lighting: it is already in the photo when the
            // watch is registered.
            // It is registered even when nothing was written: that happens when this first try
            // landed on a file the camera was still writing, and the watch is what waits for its
            // next write instead of dropping the photo for good.
            keepWatching(context, photo, sent, gain, written > 0 ? written : photo.length());
        } catch (Throwable error) {
            Log.e(TAG, "bake failed", error);
        }
    }

    /** Reads the photo, multiplies the gain in and writes it back; returns the size written. */
    private static long apply(Context context, File photo, byte[] sent, Gain gain)
        throws java.io.IOException {
        byte[] original = readAll(photo);
        if (original == null) {
            Log.i(TAG, "cannot read " + photo.getName());
            return -1;
        }
        if (!aligns(original, sent, gain)) return -1;
        if (!complete(original)) {
            // Half a picture: the frames the block points at are not in the file. Waiting a moment
            // and reading again is the watch's job, so nothing is written now.
            Log.i(TAG, photo.getName() + " is " + original.length + " B and not whole, not baking yet");
            return -1;
        }
        long start = System.currentTimeMillis();
        byte[] baked = render(original, gain);
        if (baked == null) {
            Log.i(TAG, "render failed for " + photo.getName());
            return -1;
        }
        if (!framesSane(baked)) {
            Log.i(TAG, "multi-picture offsets do not line up after the rewrite, not writing");
            return -1;
        }
        long now = photo.length();
        if (now != original.length) {
            Log.i(TAG, photo.getName() + " grew from " + original.length + " to " + now
                + " B while baking, not writing over a file still being saved");
            return -1;
        }
        if (debug()) backup(photo);
        try (OutputStream out = new FileOutputStream(photo)) {
            out.write(baked);
        }
        MediaScannerConnection.scanFile(context, new String[]{photo.getAbsolutePath()},
            new String[]{"image/jpeg"}, null);
        Log.i(TAG, "baked " + photo.getName() + " " + baked.length + " B in "
            + (System.currentTimeMillis() - start) + " ms, peak gain " + gain.max());
        return baked.length;
    }

    /** A filled photo the camera may still overwrite, and what to put back when it does. */
    private static final class Watch {
        final Context context;
        final File photo;
        final byte[] sent;
        final Gain gain;
        long written;
        long deadline;
        int repairs;

        Watch(Context context, File photo, byte[] sent, Gain gain, long written) {
            this.context = context;
            this.photo = photo;
            this.sent = sent;
            this.gain = gain;
            this.written = written;
            this.deadline = System.currentTimeMillis() + WATCH_MS;
        }
    }

    /**
     * Where watches live. One entry per filled photo, drained by a single thread: a photo taken a
     * second after another still gets its own watch, and neither blocks an upload, because nothing
     * here waits on a file - the loop only stats it every couple of seconds.
     */
    private static final java.util.List<Watch> watching = new java.util.ArrayList<>();
    private static Thread keeper;

    private static void keepWatching(Context context, File photo, byte[] sent, Gain gain,
        long written) {
        Watch watch = new Watch(context, photo, sent, gain, written);
        synchronized (watching) {
            watching.add(watch);
            if (keeper == null) {
                keeper = new Thread(FillLightBake::keepAll, "omnicam-watch");
                keeper.setDaemon(true);
                keeper.start();
            }
            watching.notifyAll();
        }
    }

    /** Stats every watched photo, and puts the lighting back into the ones that changed. */
    private static void keepAll() {
        while (true) {
            Watch[] batch;
            synchronized (watching) {
                if (watching.isEmpty()) {
                    try {
                        watching.wait();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                batch = watching.toArray(new Watch[0]);
            }
            long now = System.currentTimeMillis();
            for (Watch watch : batch) {
                if (now > watch.deadline) {
                    synchronized (watching) {
                        watching.remove(watch);
                    }
                    Log.i(TAG, "stopped watching " + watch.photo.getName() + ", "
                        + watch.repairs + " rewrite(s) after the fill");
                    continue;
                }
                long size = watch.photo.length();
                if (size == watch.written || size < 1024 * 1024) continue;
                if (!settled(watch.photo, size, WATCH_QUIET_MS)) continue;
                if (watch.repairs >= WATCH_REPAIRS) continue;
                size = watch.photo.length();
                if (size == watch.written) continue;
                Log.i(TAG, watch.photo.getName() + " changed on disk (" + watch.written + " -> "
                    + size + " B), the camera finished saving it, filling again");
                try {
                    long again = apply(watch.context, watch.photo, watch.sent, watch.gain);
                    if (again > 0) {
                        watch.written = again;
                        watch.repairs++;
                    } else {
                        // Nothing written, so the file was busy or not the picture we measured.
                        // The size just seen counts as handled: the next attempt waits for the
                        // camera to write again instead of hammering a file it is still saving.
                        watch.written = watch.photo.length();
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "refill failed for " + watch.photo.getName(), error);
                    watch.written = watch.photo.length();
                }
            }
            sleep(WATCH_POLL_MS);
        }
    }

    /** Whether the size found a moment ago still holds: writes here are minutes, not milliseconds. */
    private static boolean settled(File photo, long size, long quiet) {
        sleep(quiet);
        return photo.length() == size;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Whether the file is finished, as opposed to merely no longer growing.
     *
     * <p>Those are different questions, and the camera makes the difference matter: it posts a small
     * draft under the final name and writes the full picture over it seconds later, so a size that
     * has stopped moving proves nothing. What does prove something is the file's own account of
     * itself. The multi-picture block and the XMP item directory both come with the headers, before
     * the data they describe, and both say how much sits behind the still; a draft announces those
     * bytes and does not carry them. So the check is simply whether the promise is kept.
     *
     * <p>A file that declares nothing behind the still passes: there is nothing to wait for. That
     * keeps modes and firmware that write a plain single picture working unchanged.
     */
    static boolean complete(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4096) return false;
        if ((jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) return false;
        int end = mainEnd(jpeg);
        if (end <= 0) {
            Log.i(TAG, "no end of image in " + jpeg.length + " B, the file is still being written");
            return false;
        }
        if (!framesSane(jpeg)) {
            Log.i(TAG, "a picture the block points at is not in the file yet");
            return false;
        }
        return containerInside(jpeg, end);
    }

    /**
     * Whether the items the XMP item directory lists behind the still are all there. Their lengths
     * are summed rather than matched one by one: the directory leaves the still itself without a
     * length and measures it from the end of the file, so only the total is well defined.
     */
    private static boolean containerInside(byte[] jpeg, int end) {
        String xmp = xmp(jpeg);
        if (xmp == null) return true;
        long promised = 0;
        for (int at = xmp.indexOf("Semantic=\""); at >= 0; at = xmp.indexOf("Semantic=\"", at + 1)) {
            int close = xmp.indexOf('"', at + 10);
            if (close < 0) break;
            if ("Primary".equals(xmp.substring(at + 10, close))) continue;
            // the item's length follows its semantic, unless the next item starts first
            int length = xmp.indexOf("Length=\"", close);
            int next = xmp.indexOf("Semantic=\"", close);
            if (length < 0 || (next >= 0 && next < length)) continue;
            int digits = length + 8;
            int stop = digits;
            while (stop < xmp.length() && xmp.charAt(stop) >= '0' && xmp.charAt(stop) <= '9') stop++;
            try {
                promised += Long.parseLong(xmp.substring(digits, stop));
            } catch (NumberFormatException noLength) {
                // an item without a usable length says nothing about where the file ends
            }
        }
        long carried = jpeg.length - end;
        if (promised > carried) {
            Log.i(TAG, "the file announces " + promised + " B behind the still but carries "
                + carried + " B");
            return false;
        }
        return true;
    }

    /** The XMP packet as text, or null when the file carries none that describes a container. */
    private static String xmp(byte[] jpeg) {
        int at = 2;
        int limit = Math.min(jpeg.length, 512 * 1024);
        while (at + 4 <= limit && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) break;
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) break;
            if (marker == 0xE1 && at + 2 + length <= jpeg.length) {
                String packet = new String(jpeg, at + 4, length - 2,
                    java.nio.charset.StandardCharsets.ISO_8859_1);
                if (packet.contains("<x:xmpmeta") && packet.contains("Container:Directory")) {
                    return packet;
                }
            }
            at += 2 + length;
        }
        return null;
    }

    /**
     * Re-attaches whatever the camera stored behind the main image, and shifts the offsets that point
     * at it.
     *
     * <p>The still is not the whole file. Behind it the camera keeps a second picture - the HDR gain
     * map, at half size - and, when the live photo is on, the video the gallery plays. Their lengths
     * and positions are written down twice: as offsets in the multi-picture block (APP2, "MPF"),
     * relative to that block's own byte order mark, and as an item directory in the XMP, where the
     * still itself carries no length and is implied by the size of the file. Re-encoding the still
     * changes its length, so everything behind it moves; the MPF offsets have to move with it, and
     * the XMP directory stays correct on its own because it measures the still from the end of the
     * file rather than from the front.
     */
    private static byte[] withTrailing(byte[] file, byte[] main) {
        int end = mainEnd(file);
        if (end <= 0 || end >= file.length) return main;
        int delta = main.length - end;
        int entries = shiftMpf(main, main.length, delta);
        Log.i(TAG, "main image " + end + " -> " + main.length + " B, keeping "
            + (file.length - end) + " B of extra frames, mpf entries " + entries);
        byte[] out = new byte[main.length + file.length - end];
        System.arraycopy(main, 0, out, 0, main.length);
        System.arraycopy(file, end, out, main.length, file.length - end);
        return out;
    }
    /**
     * Every picture listed in a multi-picture block must really start where the block says. A block
     * that survived the rewrite with stale offsets - or a second copy of it - would leave the gallery
     * reading a frame out of the middle of the still, so this is checked before anything is written.
     */
    private static boolean framesSane(byte[] jpeg) {
        for (int at = 0; at + 4 < Math.min(jpeg.length, 128 * 1024); at++) {
            if (jpeg[at] != 'M' || jpeg[at + 1] != 'P' || jpeg[at + 2] != 'F' || jpeg[at + 3] != 0) {
                continue;
            }
            int tiff = at + 4;
            if (tiff + 8 > jpeg.length) return false;
            boolean big = jpeg[tiff] == 'M';
            int ifd = tiff + number(jpeg, tiff + 4, big, 4);
            if (ifd + 2 > jpeg.length) return false;
            int tags = number(jpeg, ifd, big, 2);
            for (int i = 0; i < tags; i++) {
                int entry = ifd + 2 + i * 12;
                if (entry + 12 > jpeg.length) return false;
                if (number(jpeg, entry, big, 2) != 0xB002) continue;
                int base = tiff + number(jpeg, entry + 8, big, 4);
                int images = number(jpeg, entry + 4, big, 4) / 16;
                for (int k = 1; k < images; k++) {
                    int slot = base + k * 16;
                    if (slot + 12 > jpeg.length) return false;
                    int size = number(jpeg, slot + 4, big, 4);
                    int start = tiff + number(jpeg, slot + 8, big, 4);
                    if (start + 2 > jpeg.length) return false;
                    if ((jpeg[start] & 0xFF) != 0xFF || (jpeg[start + 1] & 0xFF) != 0xD8) return false;
                    if (size <= 0 || start + size > jpeg.length) return false;
                }
            }
        }
        return true;
    }

    /** Offset just past the main image's end-of-image marker, or -1 when it cannot be found. */
    private static int mainEnd(byte[] file) {
        int at = 2;
        while (at + 4 <= file.length && (file[at] & 0xFF) == 0xFF) {
            int marker = file[at + 1] & 0xFF;
            if (marker == 0xDA) break;
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                at += 2;
                continue;
            }
            int length = ((file[at + 2] & 0xFF) << 8) | (file[at + 3] & 0xFF);
            if (length < 2) return -1;
            at += 2 + length;
        }
        // in the scan itself FF is either stuffed (00) or a restart mark, so FFD9 only marks the end
        for (int i = at; i + 1 < file.length; i++) {
            if ((file[i] & 0xFF) == 0xFF && (file[i + 1] & 0xFF) == 0xD9) return i + 2;
        }
        return -1;
    }

    /**
     * Rewrites the multi-picture block for a main image of {@code mainLength} bytes: the first entry
     * carries the main image's size, every other entry its position. Returns the number of entries
     * touched, 0 when the picture carries no such block.
     */
    private static int shiftMpf(byte[] jpeg, int mainLength, int delta) {
        int at = 2;
        while (at + 8 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) break;
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) break;
            if (marker == 0xE2 && jpeg[at + 4] == 'M' && jpeg[at + 5] == 'P'
                && jpeg[at + 6] == 'F' && jpeg[at + 7] == 0) {
                return shiftEntries(jpeg, at + 8, mainLength, delta);
            }
            at += 2 + length;
        }
        return 0;
    }

    private static int shiftEntries(byte[] jpeg, int tiff, int mainLength, int delta) {
        boolean big = jpeg[tiff] == 'M';
        int ifd = tiff + number(jpeg, tiff + 4, big, 4);
        int tags = number(jpeg, ifd, big, 2);
        for (int i = 0; i < tags; i++) {
            int entry = ifd + 2 + i * 12;
            if (entry + 12 > jpeg.length) return 0;
            if (number(jpeg, entry, big, 2) != 0xB002) continue;
            int bytes = number(jpeg, entry + 4, big, 4);
            int base = tiff + number(jpeg, entry + 8, big, 4);
            int images = bytes / 16;
            for (int k = 0; k < images; k++) {
                int slot = base + k * 16;
                if (slot + 12 > jpeg.length) return k;
                if (k == 0) {
                    write(jpeg, slot + 4, mainLength, big, 4);
                } else {
                    write(jpeg, slot + 8, number(jpeg, slot + 8, big, 4) + delta, big, 4);
                }
            }
            return images;
        }
        return 0;
    }

    private static int number(byte[] data, int at, boolean big, int size) {
        int value = 0;
        for (int i = 0; i < size; i++) {
            int octet = data[at + i] & 0xFF;
            value = big ? (value << 8) | octet : value | (octet << (8 * i));
        }
        return value;
    }

    private static void write(byte[] data, int at, int value, boolean big, int size) {
        for (int i = 0; i < size; i++) {
            int octet = big ? (value >>> (8 * (size - 1 - i))) & 0xFF : (value >>> (8 * i)) & 0xFF;
            data[at + i] = (byte) octet;
        }
    }

    private static byte[] readAll(File photo) {
        try {
            byte[] data = new byte[(int) photo.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(photo)) {
                int read = 0;
                while (read < data.length) {
                    int got = in.read(data, read, data.length - read);
                    if (got <= 0) break;
                    read += got;
                }
                return read == data.length ? data : null;
            }
        } catch (Throwable error) {
            Log.e(TAG, "read failed for " + photo.getName(), error);
            return null;
        }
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
    private static boolean aligns(byte[] original, byte[] sent, Gain gain) {
        float[][] a = luma(sent);
        float[][] b = luma(original);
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
            + fmt(mirrored) + "), leaving the photo alone");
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
    private static byte[] render(byte[] original, Gain gain) {
        Bitmap full = null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            // decoded bitmaps are immutable and setPixels() would throw
            options.inMutable = true;
            full = BitmapFactory.decodeByteArray(original, 0, original.length, options);
            if (full == null) return null;
            applyGain(full, gain);
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024 * 1024);
            if (!full.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) return null;
            byte[] encoded = out.toByteArray();
            Meta meta = metadata(original);
            if (meta == null) return encoded;
            Log.i(TAG, "keeping " + meta.count + " metadata segments, " + meta.bytes.length + " B");
            byte[] result = splice(meta.bytes, encoded);
            // this byte array is about to replace a photo, so it gets checked before it is written
            if (!verify(result, full.getWidth(), full.getHeight())) return null;
            return withTrailing(original, result);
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
    private static Meta metadata(byte[] original) {
        try {
            // headers live at the front: 4 MB is far more than the ~90 KB this camera writes
            int read = Math.min(original.length, 4 * 1024 * 1024);
            if (read < 8) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
            int count = 0;
            int at = 2;
            while (at + 4 <= read && (original[at] & 0xFF) == 0xFF) {
                int marker = original[at + 1] & 0xFF;
                if (marker == 0xDA) break;
                if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    at += 2;
                    continue;
                }
                int length = ((original[at + 2] & 0xFF) << 8) | (original[at + 3] & 0xFF);
                if (length < 2) break;
                int end = Math.min(read, at + 2 + length);
                if ((marker >= 0xE0 && marker <= 0xEF) || marker == 0xFE) {
                    out.write(original, at, end - at);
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

    /**
     * Ours, with the camera's metadata segments re-emitted right behind SOI.
     *
     * <p>Only the main scan of the re-encoded picture is taken: the encoder in this process emits a
     * multi-picture file of its own (a second frame behind the still), and copying it wholesale
     * would leave the photo with two pictures where the camera put one. Any multi-picture block the
     * encoder wrote is dropped too - the one carried over from the original file is the one that
     * describes this photo.
     */
    private static byte[] splice(byte[] meta, byte[] encoded) {
        try {
            int at = imageData(encoded);
            int end = firstEoi(encoded);
            if (end <= 0 || end < at) end = encoded.length;
            ByteArrayOutputStream out = new ByteArrayOutputStream(encoded.length + meta.length);
            out.write(encoded, 0, 2);
            out.write(meta, 0, meta.length);
            int cursor = at;
            while (cursor + 4 <= end && (encoded[cursor] & 0xFF) == 0xFF) {
                int marker = encoded[cursor + 1] & 0xFF;
                if (marker == 0xDA) break;
                int length = ((encoded[cursor + 2] & 0xFF) << 8) | (encoded[cursor + 3] & 0xFF);
                if (length < 2) break;
                boolean mpf = marker == 0xE2 && length > 6
                    && encoded[cursor + 4] == 'M' && encoded[cursor + 5] == 'P'
                    && encoded[cursor + 6] == 'F' && encoded[cursor + 7] == 0;
                if (!mpf) out.write(encoded, cursor, 2 + length);
                cursor += 2 + length;
            }
            out.write(encoded, cursor, end - cursor);
            return out.toByteArray();
        } catch (Throwable error) {
            Log.e(TAG, "splice failed", error);
            return encoded;
        }
    }

    /** Offset just past the first end-of-image mark, or -1 when the buffer carries none. */
    private static int firstEoi(byte[] jpeg) {
        for (int i = Math.max(0, imageData(jpeg)); i + 1 < jpeg.length; i++) {
            if ((jpeg[i] & 0xFF) == 0xFF && (jpeg[i + 1] & 0xFF) == 0xD9) return i + 2;
        }
        return -1;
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
