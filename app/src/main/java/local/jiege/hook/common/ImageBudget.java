package local.jiege.hook.common;

/**
 * Shared guard for full-resolution bitmap work.
 *
 * <p>The camera can save 25 MP stills, and a front still measures 4928x6560 (32.3 MP). An
 * ARGB_8888 bitmap of that size is about 129 MB before encoder buffers and temporary copies. The
 * checks use both an absolute pixel limit and the process heap size so an unusually large frame, or
 * several simultaneous bitmap buffers, falls back to leaving the camera's original file untouched
 * instead of driving the camera process into an out-of-memory kill.
 */
public final class ImageBudget {
    /** Covers the X9U's 4928x6560 still with a little room for future captures. */
    public static final long MAX_PIXELS = 36_000_000L;
    private static final long ABSOLUTE_LIMIT_BYTES = 256L * 1024L * 1024L;
    private static final long MIN_LIMIT_BYTES = 128L * 1024L * 1024L;

    private ImageBudget() {}

    /**
     * Whether the requested number of ARGB_8888 buffers fits the module's working budget.
     *
     * @param bitmaps peak full-size bitmap allocations needed at once
     */
    public static boolean permits(int width, int height, int bitmaps) {
        if (width <= 0 || height <= 0 || bitmaps <= 0) return false;
        long pixels = (long) width * (long) height;
        if (pixels > MAX_PIXELS) return false;
        long bytes = pixels * 4L * (long) bitmaps;
        return bytes <= limitBytes();
    }

    public static long limitBytes() {
        long heap = Runtime.getRuntime().maxMemory();
        long proportional = heap > Long.MAX_VALUE / 3L ? Long.MAX_VALUE : heap * 3L / 5L;
        return Math.min(ABSOLUTE_LIMIT_BYTES, Math.max(MIN_LIMIT_BYTES, proportional));
    }
}
