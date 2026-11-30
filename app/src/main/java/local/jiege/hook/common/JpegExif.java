package local.jiege.hook.common;

/**
 * Puts the camera's Exif back on a re-encoded frame.
 *
 * <p>Every still the module re-encodes (fish-eye warp, palette table) goes through
 * {@code Bitmap.compress}, which writes its own, smaller, APP1 segment. The camera's original
 * segment carries orientation, timestamp and the vendor block the gallery reads for its own
 * rendering, so the whole APP1 is copied rather than rewritten.
 */
public final class JpegExif {
    private JpegExif() {
    }

    /** The original APP1 spliced in right after the encoder's APP0, or {@code encoded} unchanged. */
    public static byte[] splice(byte[] original, byte[] encoded) {
        int[] exif = find(original);
        if (exif == null || encoded.length < 4) return encoded;
        int insertAt = 2;
        if ((encoded[2] & 0xFF) == 0xFF && (encoded[3] & 0xFF) == 0xE0 && encoded.length > 6) {
            int length = ((encoded[4] & 0xFF) << 8) | (encoded[5] & 0xFF);
            insertAt = 4 + length;
            if (insertAt >= encoded.length) insertAt = 2;
        }
        byte[] out = new byte[encoded.length + exif[1]];
        System.arraycopy(encoded, 0, out, 0, insertAt);
        System.arraycopy(original, exif[0], out, insertAt, exif[1]);
        System.arraycopy(encoded, insertAt, out, insertAt + exif[1],
            encoded.length - insertAt);
        return out;
    }

    /** {offset, length} of the APP1 segment that starts with "Exif", or null. */
    private static int[] find(byte[] jpeg) {
        int at = 2;
        while (at + 4 <= jpeg.length) {
            if ((jpeg[at] & 0xFF) != 0xFF) return null;
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) return null;
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2 || at + 2 + length > jpeg.length) return null;
            if (marker == 0xE1 && length >= 8
                    && jpeg[at + 4] == 'E' && jpeg[at + 5] == 'x' && jpeg[at + 6] == 'i'
                    && jpeg[at + 7] == 'f') {
                return new int[] {at, length + 2};
            }
            at += 2 + length;
        }
        return null;
    }
}
