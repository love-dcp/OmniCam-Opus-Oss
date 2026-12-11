package local.jiege.hook.common;

import java.io.File;

/**
 * The file half of a photo rewrite: what surrounds the picture, and how to keep it.
 *
 * <p>Every feature that re-encodes a saved still (fill light, tilt shift) hands the result to
 * {@code Bitmap.compress}, which writes a bare JPEG - its own small Exif block, no ICC profile, no
 * vendor blocks, no pictures behind the still. The camera's file has all of that, and the gallery
 * reads it, so this class puts the original's parts back:
 *
 * <ul>
 *   <li>{@link #keepMetadata} copies every APPn/COM segment of the original (Exif, XMP, ICC, the
 *       OPPO/QTI vendor blocks, and the multi-picture block) in front of the new scan;</li>
 *   <li>{@link #withTrailing} re-attaches whatever the camera stored behind the main image - the
 *       HDR gain map, the live photo's video - and shifts the offsets that point at it;</li>
 *   <li>{@link #complete} answers whether the file on disk is whole, so a still the camera is still
 *       writing is never rewritten;</li>
 *   <li>{@link #verify} is the last look before the bytes replace a photo.</li>
 * </ul>
 *
 * <p>Moved out of {@code FillLightBake}, which had grown all of it for its own rewrite; the code is
 * the same, only the tag it logs under changed.
 */
public final class JpegFile {
    private static final String TAG = "JpegFile";

    private JpegFile() {
    }

    /** Reads the whole file, or null when it cannot be read in one go. */
    public static byte[] readAll(File photo) {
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

    /**
     * Whether the file on disk is the whole picture.
     *
     * <p>A size that has stopped moving proves nothing: the camera posts a smaller draft under the
     * final name and writes the full picture over it seconds later. What does prove something is the
     * file's own account of itself. The multi-picture block and the XMP item directory both come with
     * the headers, before the data they describe, and both say how much sits behind the still; a
     * draft announces those bytes and does not carry them. So the check is simply whether the promise
     * is kept.
     *
     * <p>A file that declares nothing behind the still passes: there is nothing to wait for. That
     * keeps modes and firmware that write a plain single picture working unchanged.
     */
    public static boolean complete(byte[] jpeg) {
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
     * The original's marker segments in front of {@code encoded}, then whatever sat behind the
     * original's main image.
     *
     * <p>Returns {@code encoded} untouched when the original carries no metadata to keep.
     */
    public static byte[] keepEverything(byte[] original, byte[] encoded) {
        return keepEverything(original, encoded, true);
    }

    /**
     * {@code keepTrailing == false} writes a plain SDR still: the marker segments in front of the
     * image are carried over, the frames behind it (the Ultra HDR gain map), the multi-picture
     * block that points at them, and the XMP container declaration that advertises them are not.
     *
     * <p>A gain map describes the camera's own pixels. Once the picture is re-encoded - blurred,
     * softened, redrawn - it no longer matches, and the gallery still applies it on top: measured on
     * a tilt still whose main image was neutral (mean RGB 103/104/95 in the file), the phone showed
     * the photo bright orange. Dropping the trailing frames is what keeps what the user sees equal to
     * what the decoder sees.
     */
    public static byte[] keepEverything(byte[] original, byte[] encoded, boolean keepTrailing) {
        Meta meta = metadata(original, keepTrailing);
        byte[] spliced = meta == null ? encoded : splice(meta.bytes, encoded);
        Log.i(TAG, "keeping " + (meta == null ? "no" : String.valueOf(meta.count))
            + " metadata segments, main image " + mainEnd(original) + " -> " + mainEnd(spliced) + " B"
            + (keepTrailing ? "" : ", trailing frames dropped"));
        return keepTrailing ? withTrailing(original, spliced) : spliced;
    }

    /**
     * Every marker segment the camera put in front of the image data - Exif, XMP, the ICC profile,
     * and the vendor blocks (OPPO writes two APP4 "QTI Debug Metadata" segments, and a live photo
     * hangs its multi-picture MPF block on APP2). Null if the file carries none.
     *
     * <p>With {@code keepTrailing == false} the multi-picture block and the XMP container directory
     * are left behind as well: both point at frames that are not being carried over. Keeping only
     * the MPF removed leaves a file whose XMP still claims an HDR gain map is present.
     */
    private static Meta metadata(byte[] original, boolean keepTrailing) {
        try {
            // headers live at the front: 4 MB is far more than the ~90 KB this camera writes
            int read = Math.min(original.length, 4 * 1024 * 1024);
            if (read < 8) return null;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(128 * 1024);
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
                if (marker >= 0xE0 && marker <= 0xEF || marker == 0xFE) {
                    // The colour profile describes the camera's own pixels. The rewritten picture is
                    // decoded to sRGB (BitmapFactory does that unless asked otherwise) and re-encoded
                    // as sRGB, so carrying the original profile over double-applies it: measured on a
                    // tilt still, the blue channel went 4 -> 39 against the untouched copy. Everything
                    // else (Exif, XMP, the vendor blocks, the multi-picture block) is carried as before.
                    boolean icc = marker == 0xE2 && end - at > 12
                        && original[at + 4] == 'I' && original[at + 5] == 'C' && original[at + 6] == 'C';
                    boolean mpf = !keepTrailing && marker == 0xE2 && end - at > 8
                        && original[at + 4] == 'M' && original[at + 5] == 'P'
                        && original[at + 6] == 'F' && original[at + 7] == 0;
                    boolean xmpContainer = !keepTrailing && marker == 0xE1
                        && contains(original, at + 4, end, "Container:Directory");
                    if (!icc && !mpf && !xmpContainer) {
                        out.write(original, at, end - at);
                        count++;
                    }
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
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(encoded.length + meta.length);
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
    public static byte[] withTrailing(byte[] file, byte[] main) {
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
    public static boolean framesSane(byte[] jpeg) {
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
    public static int mainEnd(byte[] file) {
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
        if (ifd + 2 > jpeg.length) return 0;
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

    private static boolean contains(byte[] data, int from, int to, String text) {
        int limit = to - text.length();
        outer:
        for (int at = Math.max(0, from); at <= limit; at++) {
            for (int i = 0; i < text.length(); i++) {
                if ((data[at + i] & 0xFF) != text.charAt(i)) continue outer;
            }
            return true;
        }
        return false;
    }

    /**
     * A last look at the bytes before they replace a photo. The frame header and the quantisation
     * tables have to still be in front of the scan and the file has to end in an end-of-image mark;
     * a splice that cut one of them would leave a file no decoder can open.
     */
    public static boolean verify(byte[] jpeg, int width, int height) {
        android.graphics.BitmapFactory.Options probe = new android.graphics.BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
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

    /**
     * {@link #verify} for a still that carries trailing frames (the HDR gain map, a live photo's
     * video). The file as a whole does not end in an end-of-image mark in that case - the gain map
     * does - so the check is made on the main image instead: everything up to {@link #mainEnd} has
     * to be a complete scan. Used where the camera's own file had trailing frames and they are kept.
     */
    public static boolean verifyMain(byte[] jpeg, int width, int height) {
        android.graphics.BitmapFactory.Options probe = new android.graphics.BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
        if (probe.outWidth != width || probe.outHeight != height) {
            Log.i(TAG, "verifyMain: bounds " + probe.outWidth + "x" + probe.outHeight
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
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                frame = true;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) break;
            at += 2 + length;
        }
        int end = mainEnd(jpeg);
        boolean eoi = end > 2 && (jpeg[end - 2] & 0xFF) == 0xFF && (jpeg[end - 1] & 0xFF) == 0xD9;
        if (!tables || !frame || !eoi) {
            Log.i(TAG, "verifyMain: tables=" + tables + " frame=" + frame + " eoi=" + eoi
                + " mainEnd=" + end + " of " + jpeg.length);
            return false;
        }
        return true;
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
}
