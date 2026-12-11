package local.jiege.hook.pop;

import android.os.Environment;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import local.jiege.hook.common.ImageBudget;
import local.jiege.hook.common.JpegExif;
import local.jiege.hook.common.Log;

/**
 * POP fish-eye, still half, done in software.
 *
 * <p>On PKJ110 the lens previews correctly once the Meishe library is swapped in, but the saved
 * frame never carries it: the still is produced by APS, whose fish-eye parameter the X8U engine
 * does not read. The V4 port sidesteps that by warping the finished JPEG.
 *
 * <p>Measured 2026-11-30 on 7.006.352: the saver first publishes a plain JPEG, then a background
 * pass rewrites the same file in place into a jxrs container (front main image, payload region,
 * JSON index, "jxrs" trailer). Neither {@code File.renameTo} nor {@code Files.move} fires for the
 * final content and the bytes {@code FormatConverter.getDataFromHardwareBuffer} returns are
 * discarded, so both legacy paths below stay as cheap probes only. inotify cannot help either --
 * the FUSE-backed {@code /storage/emulated} never delivers {@code CLOSE_WRITE} to the camera
 * process -- so the watcher is a poller, armed by the converter probe on each capture and
 * sweeping the save directory every two seconds until the container rewrite has landed, then
 * going fully idle (no waking thread between captures). A plain JPEG is warped wholesale, a
 * container by replacing only its top-level JPEG regions with warped ones padded back to their
 * original lengths, so every payload offset in the container index stays valid.
 *
 * <p>Outputs carry a JPEG COM marker ("OpusFX4"); payloads carrying any OpusFX stamp are skipped,
 * which makes the whole pipeline idempotent against repeated writes.
 *
 * <p>Only runs while the POP lens is on ({@link PopFisheyeSupport#lensRequested()}).
 * {@code persist.omnicam.fisheye.still=0} turns it off without a rebuild.
 */
public final class PopStillFisheye {
    private static final String TAG = "PopStillFish";
    private static final String CONVERTER = "com.oplus.camera.jni.FormatConverter";
    private static final String PROP = "persist.omnicam.fisheye.still";
    /** Below this a payload is a thumbnail or a preview dump, never the frame the user keeps. */
    private static final int MIN_STILL_BYTES = 900 * 1024;
    /**
     * Region floor inside a container. The half-resolution display images the gallery renders
     * from run ~700 KB on framed (inst film) stills -- the frame crop shrinks them below the
     * still floor, which is exactly why framed shots showed no effect while unframed ones did
     * (measured 2026-11-30 21:38). 300 KB still excludes the ~25 KB thumbnail.
     */
    private static final int MIN_REGION_BYTES = 300 * 1024;
    /** A corrupt or unrelated file must not turn one sweep into an unbounded memory allocation. */
    private static final int MAX_FILE_BYTES = 96 * 1024 * 1024;
    /** The measured container has four large JPEG regions; keep a fixed ceiling for malformed input. */
    private static final int MAX_REGIONS = 8;
    /** Bound work done by one sweep when a camera burst leaves many new files. */
    private static final int MAX_CANDIDATES_PER_SWEEP = 8;
    /** Remember rejected or completed file versions so the two-second poller does not decode them again. */
    private static final int MAX_REMEMBERED_FILES = 64;
    /** Mesh resolution; V4 uses 48 and it is smooth enough at 50 MP without costing seconds. */
    private static final int MESH = 48;
    /** COM-segment prefix stamped on warped output; any version means "already warped". */
    private static final String MARK = "OpusFX4";
    private static final String MARK_PREFIX = "OpusFX";
    /** Only files whose name ends like this are candidate stills. */
    private static final String SUFFIX = ".jpg";
    private static volatile boolean installed;
    /**
     * Scanner window state. inotify is unreliable on the FUSE-backed {@code /storage/emulated}
     * (measured: no {@code CLOSE_WRITE} ever reaches the camera process), so the watcher below is
     * a plain poller, armed by the converter probe when a capture happens and sweeping the save
     * directory every two seconds until shortly after the background container rewrite lands.
     */
    private static volatile long windowFrom;
    private static volatile long windowUntil;
    private static Thread scanner;
    private static final Map<String, Signature> REMEMBERED = new LinkedHashMap<>();

    private PopStillFisheye() {}

    public static synchronized void install(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        if (!enabled()) {
            Log.i(TAG, "still fish-eye off by property");
            return;
        }
        // A wide first window also picks up stills taken shortly before the process restarted.
        startWatching(System.currentTimeMillis() - 15 * 60_000);
        // Cheap probes: on 7.006.352 neither decides the saved file, but keeping them means the
        // log still shows when a still passes through, and older builds that route the saver
        // through the converter or a rename keep working.
        try {
            Class<?> converter = XposedHelpers.findClass(CONVERTER, classLoader);
            XposedBridge.hookAllMethods(converter, "getDataFromHardwareBuffer", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!PopFisheyeSupport.lensRequested()) return;
                    Object result = param.getResult();
                    if (result instanceof byte[] && ((byte[]) result).length >= MIN_STILL_BYTES) {
                        Log.i(TAG, "still seen via converter, " + ((byte[]) result).length + "B");
                        startWatching(System.currentTimeMillis() - 5_000);
                    }
                }
            });
        } catch (Throwable ignored) {}
        try {
            Class<?> files = Class.forName("java.nio.file.Files");
            XposedBridge.hookAllMethods(files, "move", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 2) return;
                        if (!(param.args[0] instanceof Path) || !(param.args[1] instanceof Path)) return;
                        handlePublish(((Path) param.args[0]).toFile(),
                            ((Path) param.args[1]).toFile(), "move");
                    } catch (Throwable error) {
                        Log.e(TAG, "still fish-eye (move) failed", error);
                    }
                }
            });
        } catch (Throwable ignored) {}
        try {
            XposedHelpers.findAndHookMethod(File.class, "renameTo", File.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        handlePublish((File) param.thisObject, (File) param.args[0], "renameTo");
                    } catch (Throwable error) {
                        Log.e(TAG, "still fish-eye (rename) failed", error);
                    }
                }
            });
        } catch (Throwable ignored) {}
        Log.i(TAG, "still fish-eye installed");
    }

    /**
     * Arms the sweep window and starts the poller once. The poller is NOT permanent: it exits as
     * soon as the window closes and a later arm starts a fresh one, so between captures the
     * camera process carries no waking thread at all. The window state and the thread lifecycle
     * share one lock: an arm that lands while the old thread is on its way out either sees the
     * thread alive (and the thread, re-checking under the lock, finds the extended window and
     * keeps going) or sees it gone (and starts a fresh one) -- never a window with no poller.
     */
    private static void startWatching(long from) {
        synchronized (PopStillFisheye.class) {
            windowFrom = from;
            windowUntil = System.currentTimeMillis() + 240_000;
            if (scanner != null && scanner.isAlive()) return;
            final File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DCIM), "Camera");
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    while (true) {
                        synchronized (PopStillFisheye.class) {
                            if (System.currentTimeMillis() >= windowUntil) {
                                // The read above raced a concurrent arm: re-checked under the
                                // lock, so a window that was just extended keeps the thread.
                                if (System.currentTimeMillis() >= windowUntil) {
                                    if (scanner == Thread.currentThread()) scanner = null;
                                    Log.i(TAG, "sweep window closed, poller idle");
                                    return;
                                }
                            }
                        }
                        try {
                            if (PopFisheyeSupport.lensRequested()) {
                                File[] files = dir.listFiles();
                                if (files != null) {
                                    int candidates = 0;
                                    for (File file : files) {
                                        String name = file.getName();
                                        if (name.startsWith(".") || !name.toLowerCase().endsWith(SUFFIX)) continue;
                                        if (file.lastModified() < windowFrom) continue;
                                        // A file the saver is still writing parses as a truncated
                                        // container; skipping the last two seconds avoids burning
                                        // a full 15 MB read per sweep during the write window.
                                        if (System.currentTimeMillis() - file.lastModified() < 1_500) continue;
                                        if (++candidates > MAX_CANDIDATES_PER_SWEEP) break;
                                        handleFileAfterClose(file);
                                    }
                                }
                            }
                        } catch (Throwable error) {
                            Log.e(TAG, "still sweep failed", error);
                        }
                        SystemClock.sleep(2_000);
                    }
                }
            }, "opus-still-sweep");
            scanner = thread;
            thread.setDaemon(true);
            thread.start();
            Log.i(TAG, "still fish-eye sweeping " + dir.getAbsolutePath());
        }
    }

    /** Runs after the saver closed a file: warp it, in place, once. */
    private static void handleFileAfterClose(File file) {
        long length = file.length();
        if (length < MIN_STILL_BYTES || length > MAX_FILE_BYTES) return;
        if (!PopFisheyeSupport.lensRequested()) return;
        if (hasMarkOnDisk(file)) {
            remember(file);
            return;
        }
        Signature before = remember(file);
        if (before == null) return;
        byte[] jpeg = readAll(file);
        if (jpeg == null || !isStillJpeg(jpeg) || hasMark(jpeg)) return;
        byte[] out = isContainer(jpeg) ? warpContainer(jpeg) : render(jpeg);
        if (out == null || out.length == 0) return;
        if (file.length() != before.length || file.lastModified() != before.modified) {
            Log.i(TAG, "still changed while warping, leaving it for the next sweep: "
                + file.getName());
            return;
        }
        if (replaceInPlace(file, out)) {
            Log.i(TAG, "still warped at close: " + file.getName()
                + " " + jpeg.length + " -> " + out.length);
        }
    }

    /** Same decision tree for the legacy move/rename path; the move then publishes warped bytes. */
    private static void handlePublish(File source, File target, String via) {
        if (source == null || target == null) return;
        String name = source.getName();
        if (name.startsWith(".")) return;
        if (!PopFisheyeSupport.lensRequested()) return;
        if (!source.isFile() || !name.toLowerCase().endsWith(SUFFIX)) return;
        long length = source.length();
        if (length < MIN_STILL_BYTES || length > MAX_FILE_BYTES) return;
        if (hasMarkOnDisk(source)) {
            remember(source);
            return;
        }
        Signature before = remember(source);
        if (before == null) return;
        byte[] jpeg = readAll(source);
        if (jpeg == null || !isStillJpeg(jpeg) || hasMark(jpeg)) return;
        byte[] out = render(jpeg);
        if (out == null || out.length == 0) return;
        if (!source.isFile() || source.length() != before.length
            || source.lastModified() != before.modified) {
            Log.i(TAG, "published still changed while warping: " + name);
            return;
        }
        if (replaceInPlace(source, out)) {
            Log.i(TAG, "still warped at " + via + ": " + name
                + " " + jpeg.length + " -> " + out.length);
        }
    }

    /** A container ends with the "jxrs" magic plus a little-endian index length. */
    private static boolean isContainer(byte[] data) {
        return data.length > 8 && data[data.length - 8] == 'j'
            && data[data.length - 7] == 'x' && data[data.length - 6] == 'r'
            && data[data.length - 5] == 's';
    }

    /**
     * Warps every top-level JPEG inside the container, each padded back to its exact original
     * length so the payload region and the JSON index stay byte-identical. The gallery renders the
     * photo from the container's embedded source image ({@code src.image}), not from the front
     * image, so replacing only the front image changes nothing on screen -- measured 2026-11-30
     * 21:12, hence the multi-region sweep. Measured shapes: a 26 MP front image, a 26 MP
     * {@code src.image} and two 6.5 MP helpers; all are warped.
     */
    private static byte[] warpContainer(byte[] data) {
        java.util.ArrayList<int[]> regions = new java.util.ArrayList<int[]>();
        int at = 0;
        while (at + 4 <= data.length) {
            int soi = findSoi(data, at);
            if (soi < 0) break;
            int end = jpegEnd(data, soi);
            if (end < 0) { at = soi + 3; continue; }
            if (end - soi >= MIN_REGION_BYTES) {
                if (regions.size() >= MAX_REGIONS) {
                    Log.i(TAG, "container has more than " + MAX_REGIONS
                        + " large JPEG regions, ignoring the rest");
                    break;
                }
                regions.add(new int[] {soi, end});
            }
            at = end;
        }
        if (regions.isEmpty()) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
            int cursor = 0;
            for (int[] region : regions) {
                int length = region[1] - region[0];
                out.write(data, cursor, region[0] - cursor);          // gap bytes stay as-is
                byte[] seg = new byte[length];
                System.arraycopy(data, region[0], seg, 0, length);
                // Decode and mesh-warp once, then try the quality ladder on that same bitmap. The
                // previous loop decoded the full region again for every quality that did not fit.
                byte[] warped = renderToFit(seg, length - 64);
                if (warped != null) {
                    out.write(warped, 0, warped.length);
                    padWithCom(out, length - warped.length);
                } else {
                    out.write(seg, 0, seg.length);
                }
                cursor = region[1];
            }
            out.write(data, cursor, data.length - cursor);
            return out.toByteArray();
        } catch (Throwable error) {
            return null;
        }
    }

    /** Offset of the next SOI marker at or after {@code from}, or -1. */
    private static int findSoi(byte[] d, int from) {
        for (int i = from; i + 2 < d.length; i++) {
            if (d[i] == (byte) 0xFF && d[i + 1] == (byte) 0xD8 && d[i + 2] == (byte) 0xFF) return i;
        }
        return -1;
    }

    /**
     * Walks the JPEG segment chain from {@code start} and returns the offset just past its EOI, or
     * -1. Segment lengths are trusted; the entropy stream after SOS runs to the first EOI.
     */
    private static int jpegEnd(byte[] d, int start) {
        int i = start + 2;
        while (i + 3 < d.length) {
            if (d[i] != (byte) 0xFF) { i++; continue; }
            int m = d[i + 1] & 0xFF;
            if (m == 0xFF) { i++; continue; }
            if (m == 0xD9) return i + 2;
            if (m == 0x01 || (m >= 0xD0 && m <= 0xD7)) { i += 2; continue; }
            int len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
            if (len < 2) return -1;
            if (m == 0xDA) {
                i += 2 + len;
                while (i + 1 < d.length) {
                    if (d[i] == (byte) 0xFF && d[i + 1] == (byte) 0xD9) return i + 2;
                    i++;
                }
                return -1;
            }
            i += 2 + len;
        }
        return -1;
    }

    /**
     * Appends exactly {@code fill} bytes of padding: COM segments (4-byte header + payload) while
     * the remainder allows one, then raw zero bytes for a tiny leftover. Every byte is accounted
     * for -- an earlier draft forgot the 4 header bytes per segment, which shifted the whole
     * payload region and broke the container index (2026-11-30 21:14, +80 bytes over 20 segments).
     */
    private static void padWithCom(ByteArrayOutputStream out, int fill) throws Throwable {
        byte[] zeros = new byte[8192];
        while (fill >= 4 + 2) {
            int seg = Math.min(fill - 4, 65535 - 2);
            out.write(0xFF); out.write(0xFE);
            int len = seg + 2;
            out.write((len >> 8) & 0xFF); out.write(len & 0xFF);
            int left = seg;
            while (left > 0) {
                int count = Math.min(left, zeros.length);
                out.write(zeros, 0, count);
                left -= count;
            }
            fill -= seg + 4;
        }
        for (; fill > 0; fill--) out.write(0);
    }

    private static boolean enabled() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, PROP, "1");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return true;
        }
    }

    private static boolean isStillJpeg(byte[] data) {
        if (data.length < MIN_STILL_BYTES) return false;
        return (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8
            && (data[2] & 0xFF) == 0xFF;
    }

    /** Reads a whole file, or null when it cannot be read before the saver wins the race. */
    private static byte[] readAll(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                (int) Math.min(file.length(), MAX_FILE_BYTES));
            byte[] chunk = new byte[64 * 1024];
            int read;
            while ((read = in.read(chunk)) > 0) out.write(chunk, 0, read);
            return out.toByteArray();
        } catch (Throwable error) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Writes {@code bytes} over {@code file} through a same-directory temp file and an atomic
     * move, so a crash mid-write never leaves a half image behind. True when the swap happened.
     * The temp name starts with a dot, which the CLOSE_WRITE filter skips -- no observer loop.
     */
    private static boolean replaceInPlace(File file, byte[] bytes) {
        File temp = null;
        try {
            temp = File.createTempFile(".opusfx-", ".tmp", file.getParentFile());
            FileOutputStream out = new FileOutputStream(temp);
            try {
                out.write(bytes);
                out.getFD().sync();
            } finally {
                out.close();
            }
            Path from = temp.toPath();
            Path to = file.toPath();
            try {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicUnsupported) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Throwable error) {
            if (temp != null && temp.exists()) try { temp.delete(); } catch (Throwable ignored) {}
            Log.i(TAG, "in-place replace failed on " + file.getName() + ": " + error);
            return false;
        }
    }

    /**
     * True when the payload already carries any OpusFX revision marker (in its first 4 KiB).
     * Matching every revision keeps files touched by older builds out of the way even after the
     * marker version moves on.
     */
    private static boolean hasMark(byte[] jpeg) {
        int limit = Math.min(jpeg.length, 4096) - 6;
        for (int i = 2; i < limit; i++) {
            if (jpeg[i] == 'O' && jpeg[i + 1] == 'p' && jpeg[i + 2] == 'u' && jpeg[i + 3] == 's'
                && jpeg[i + 4] == 'F' && jpeg[i + 5] == 'X') {
                return true;
            }
        }
        return false;
    }

    /** Checks the marker without loading a 15-90 MB container into memory again. */
    private static boolean hasMarkOnDisk(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] head = new byte[4096];
            int count = 0;
            while (count < head.length) {
                int read = in.read(head, count, head.length - count);
                if (read <= 0) break;
                count += read;
            }
            if (count < 2) return false;
            byte[] data = count == head.length ? head : java.util.Arrays.copyOf(head, count);
            return hasMark(data);
        } catch (Throwable error) {
            return false;
        }
    }

    /** Inserts the {@link #MARK} as a JPEG COM segment right after the SOI marker. */
    private static byte[] insertMark(byte[] jpeg) {
        if (hasMark(jpeg)) return jpeg;
        int commentLength = MARK.length() + 2;           // segment length counts itself
        byte[] out = new byte[jpeg.length + 2 + 2 + commentLength];
        out[0] = jpeg[0];
        out[1] = jpeg[1];                                 // SOI
        int at = 2;
        out[at++] = (byte) 0xFF;
        out[at++] = (byte) 0xFE;                          // COM
        out[at++] = (byte) ((commentLength >> 8) & 0xFF);
        out[at++] = (byte) (commentLength & 0xFF);
        for (int k = 0; k < MARK.length(); k++) out[at++] = (byte) MARK.charAt(k);
        System.arraycopy(jpeg, 2, out, at, jpeg.length - 2);
        return out;
    }

    /** Decode, warp, re-encode at {@code quality} with the original Exif segment put back on top. */
    private static byte[] render(byte[] jpeg) {
        return render(jpeg, new int[] {96}, Integer.MAX_VALUE);
    }

    private static byte[] renderToFit(byte[] jpeg, int maxLength) {
        return render(jpeg, new int[] {96, 90, 85, 80, 75}, maxLength);
    }

    private static byte[] render(byte[] jpeg, int[] qualities, int maxLength) {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
        if (!ImageBudget.permits(probe.outWidth, probe.outHeight, 2)) {
            Log.i(TAG, "region " + probe.outWidth + "x" + probe.outHeight
                + " is too large for the fish-eye pass");
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap source = null;
        Bitmap warped = null;
        try {
            source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (source == null) return null;
            warped = circular(source);
            for (int quality : qualities) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
                if (!warped.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null;
                byte[] candidate = insertMark(JpegExif.splice(jpeg, out.toByteArray()));
                if (candidate.length <= maxLength) return candidate;
            }
            return null;
        } catch (OutOfMemoryError memoryError) {
            Log.e(TAG, "not enough memory to warp the still", memoryError);
            return null;
        } finally {
            if (warped != null && warped != source) warped.recycle();
            if (source != null) source.recycle();
        }
    }

    /**
     * Records the file version before doing expensive work and returns the snapshot, or null when
     * that exact size/timestamp was already handled. A later camera write changes the signature and
     * is therefore eligible again.
     */
    private static Signature remember(File file) {
        Signature current = new Signature(file.length(), file.lastModified());
        synchronized (REMEMBERED) {
            String path = file.getAbsolutePath();
            Signature previous = REMEMBERED.get(path);
            if (current.equals(previous)) return null;
            REMEMBERED.put(path, current);
            while (REMEMBERED.size() > MAX_REMEMBERED_FILES) {
                REMEMBERED.remove(REMEMBERED.keySet().iterator().next());
            }
            return current;
        }
    }

    private static final class Signature {
        final long length;
        final long modified;

        Signature(long length, long modified) {
            this.length = length;
            this.modified = modified;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Signature)) return false;
            Signature signature = (Signature) other;
            return length == signature.length && modified == signature.modified;
        }

        @Override public int hashCode() {
            return 31 * Long.hashCode(length) + Long.hashCode(modified);
        }
    }

    /**
     * The circular projection. The base mapping {@code dest(r) = A * atan(r)} (A = 0.997*4/PI,
     * the V4 still math) fills the disc with the inscribed circle but on a normal-field input
     * reads as a plain circular crop -- measured against the V4 sample IMG20261130073543, whose
     * disc geometry is identical. The look the user calls fisheye is the ACCIDENTAL double pass
     * the 3.1.46 -> 3.1.47 mark bump produced, so the composite is baked in as one mapping:
     * {@code dest(r) = A * atan(A * atan(r))} -- same disc rim, stronger centre magnification and
     * rim squeeze. Corners fall outside and stay black; a radial gradient fading over the last
     * pixel softens the rim the way the preview does.
     */
    private static Bitmap circular(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        float cx = width * 0.5f;
        float cy = height * 0.5f;
        float base = Math.min(cx, cy);
        float radius = base * 0.997f;
        // Dimensionless double-pass gain: dest(r) = A*atan(A*atan(r)), r normalised by base.
        double gain = 0.997 * 4.0 / Math.PI;
        float[] verts = new float[(MESH + 1) * (MESH + 1) * 2];
        int at = 0;
        for (int y = 0; y <= MESH; y++) {
            float ny = (y / (float) MESH * height - cy) / base;
            for (int x = 0; x <= MESH; x++) {
                float nx = (x / (float) MESH * width - cx) / base;
                double r = Math.hypot(nx, ny);
                double k = r < 1e-6
                    ? base * gain * gain
                    : base * gain * Math.atan(gain * Math.atan(r)) / r;
                verts[at++] = (float) (nx * k) + cx;
                verts[at++] = (float) (ny * k) + cy;
            }
        }
        Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmapMesh(source, MESH, MESH, verts, 0, null, 0, paint);
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setShader(new RadialGradient(cx, cy, radius,
            new int[] {0x00000000, 0xFF000000},
            new float[] {1f - 1f / radius, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, width, height, rim);
        return out;
    }

}
