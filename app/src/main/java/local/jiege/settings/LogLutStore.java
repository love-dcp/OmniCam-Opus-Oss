package local.jiege.settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import local.jiege.lut.Rec709LutBaker;

/**
 * The LUTs the user imports into the LOG engine (plain Java, no Android). Files lie flat in the module's LSPosed
 * preferences directory next to MasterFilterStore's, which the camera copies to files/jiege/mastercolor/user
 * (MasterColor.syncLogLuts):
 *   <dir>/log_luts.txt     "next\t<n>", then one "<n>\t<base>\t<mode>\t<title>" per LUT
 *   <dir>/log_lut_<n>      "MCLOGUSR", u32 version 1, u32 mode, u32 size, u16[size^3 * 3] (/ 65535), red fastest
 * A LUT belongs to one base (LogStyle.BASES): it takes that log. Mode 0: log -> Rec.709 (BT.1886), the finished picture;
 * mode 1: log -> log, an ARRI Look Library look recognised by its fingerprint (assets/log_fingerprints.bin), which the
 * engine follows with ARRI's display transforms. n is never reused, so the camera's caches and a stale selection stay
 * unambiguous.
 */
public final class LogLutStore {
    public static final String LIST = "log_luts.txt";
    public static final String LUT_PREFIX = "log_lut_";
    private static final int MAX_SIZE = 65;
    private static final double FINGERPRINT_TOLERANCE = 0.004;

    /** One imported LUT. */
    public static final class Item {
        public final int id;
        public final String base;
        public final int mode;
        public final String title;

        Item(int id, String base, int mode, String title) {
            this.id = id;
            this.base = base;
            this.mode = mode;
            this.title = title;
        }
    }

    private final File dir;

    public LogLutStore(File dir) {
        this.dir = dir;
    }

    public static File lutFile(File dir, int id) {
        return new File(dir, LUT_PREFIX + id);
    }

    public synchronized java.util.List<Item> items(String base) throws IOException {
        java.util.List<Item> out = new ArrayList<>();
        for (Item item : read().items) if (item.base.equals(base)) out.add(item);
        return out;
    }

    public synchronized boolean exists(int id) {
        try {
            for (Item item : read().items) if (item.id == id) return true;
        } catch (IOException ignored) {
        }
        return false;
    }

    /**
     * Adds a .cube for `base`; returns its id. `fingerprints` (assets/log_fingerprints.bin, may be null) recognises the
     * ARRI Look Library's log -> log looks of an ARRI base.
     */
    public synchronized int importCube(String base, String fileName, InputStream in, byte[] fingerprints) throws IOException {
        Rec709LutBaker.Cube cube = Rec709LutBaker.parse(new InputStreamReader(in, StandardCharsets.UTF_8));
        if (!cube.unitDomain()) throw new IOException("不支持非 0–1 输入范围的 LUT");
        int n = cube.size();
        int size = n <= MAX_SIZE ? n : MAX_SIZE;
        int mode = isArriLook(base, cube, fingerprints) ? 1 : 0;
        ByteBuffer buf = ByteBuffer.allocate(8 + 12 + size * size * size * 6).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("MCLOGUSR".getBytes(StandardCharsets.US_ASCII)).putInt(1).putInt(mode).putInt(size);
        for (int b = 0; b < size; b++)
            for (int g = 0; g < size; g++)
                for (int r = 0; r < size; r++) {
                    double[] v = sample(cube, r / (double) (size - 1), g / (double) (size - 1), b / (double) (size - 1));
                    for (int c = 0; c < 3; c++) buf.putShort((short) Math.round(Math.max(0, Math.min(1, v[c])) * 65535));
                }
        Listing list = read();
        int id = list.next;
        write(lutFile(dir, id), buf.array());
        list.items.add(new Item(id, base, mode, MasterFilterStore.titleOf(fileName)));
        list.next = id + 1;
        save(list);
        return id;
    }

    public synchronized void rename(int id, String title) throws IOException {
        String cleaned = title == null ? "" : title.replace('\t', ' ').replace('\n', ' ').trim();
        if (cleaned.isEmpty()) throw new IllegalArgumentException("名称不能为空");
        Listing list = read();
        for (int i = 0; i < list.items.size(); i++) {
            Item item = list.items.get(i);
            if (item.id == id) {
                list.items.set(i, new Item(id, item.base, item.mode, cleaned));
                save(list);
                return;
            }
        }
        throw new IllegalArgumentException("未找到该 LUT");
    }

    public synchronized void delete(int id) throws IOException {
        Listing list = read();
        list.items.removeIf(item -> item.id == id);
        save(list);
        lutFile(dir, id).delete();
    }

    // ---- ARRI Look Library recognition -----------------------------------------------------------

    private static boolean isArriLook(String base, Rec709LutBaker.Cube cube, byte[] prints) {
        int wanted = "arri_c3".equals(base) ? 0 : "arri_c4".equals(base) ? 1 : -1;
        if (wanted < 0 || prints == null || prints.length < 12) return false;
        ByteBuffer in = ByteBuffer.wrap(prints).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[8];
        in.get(magic);
        if (!"MCLOGFP1".equals(new String(magic, StandardCharsets.US_ASCII))) return false;
        int count = in.getInt();
        double[] own = new double[125 * 3];
        for (int b = 0, k = 0; b < 5; b++)
            for (int g = 0; g < 5; g++)
                for (int r = 0; r < 5; r++, k++) {
                    double[] v = sample(cube, r / 4.0, g / 4.0, b / 4.0);
                    for (int c = 0; c < 3; c++) own[k * 3 + c] = Math.max(0, Math.min(1, v[c]));
                }
        for (int i = 0; i < count && in.remaining() >= 4 + 750; i++) {
            int which = in.getInt();
            boolean match = which == wanted;
            for (int j = 0; j < 375; j++) {
                double ref = (in.getShort() & 0xffff) / 65535.0;
                if (Math.abs(ref - own[j]) > FINGERPRINT_TOLERANCE) match = false;
            }
            if (match) return true;
        }
        return false;
    }

    /** Trilinear sample of the cube at (r, g, b) in [0, 1]. */
    private static double[] sample(Rec709LutBaker.Cube cube, double r, double g, double b) {
        int n = cube.size();
        double[] p = {r * (n - 1), g * (n - 1), b * (n - 1)};
        int[] i0 = new int[3];
        double[] f = new double[3];
        for (int c = 0; c < 3; c++) {
            i0[c] = Math.min((int) Math.floor(p[c]), n - 2);
            f[c] = p[c] - i0[c];
        }
        double[] out = new double[3];
        for (int db = 0; db < 2; db++)
            for (int dg = 0; dg < 2; dg++)
                for (int dr = 0; dr < 2; dr++) {
                    double w = (dr == 1 ? f[0] : 1 - f[0]) * (dg == 1 ? f[1] : 1 - f[1]) * (db == 1 ? f[2] : 1 - f[2]);
                    int at = ((i0[2] + db) * n + (i0[1] + dg)) * n + (i0[0] + dr);
                    for (int c = 0; c < 3; c++) out[c] += w * cube.value(at, c);
                }
        return out;
    }

    // ---- list file -------------------------------------------------------------------------------

    private static final class Listing {
        int next = 1;
        final java.util.List<Item> items = new ArrayList<>();
    }

    private Listing read() throws IOException {
        Listing list = new Listing();
        File file = new File(dir, LIST);
        if (!file.isFile()) return list;
        for (String line : new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).split("\n")) {
            String[] f = line.split("\t", -1);
            try {
                if (f.length == 2 && f[0].equals("next")) list.next = Math.max(list.next, Integer.parseInt(f[1]));
                else if (f.length == 4) list.items.add(new Item(Integer.parseInt(f[0]), f[1], Integer.parseInt(f[2]), f[3]));
            } catch (NumberFormatException ignored) {
            }
        }
        for (Item item : list.items) list.next = Math.max(list.next, item.id + 1);
        return list;
    }

    private void save(Listing list) throws IOException {
        StringBuilder text = new StringBuilder("next\t").append(list.next).append('\n');
        for (Item item : list.items)
            text.append(item.id).append('\t').append(item.base).append('\t').append(item.mode).append('\t').append(item.title).append('\n');
        write(new File(dir, LIST), text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void write(File file, byte[] bytes) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        File temp = new File(parent, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(bytes);
        }
        temp.setReadable(true, false);
        if (!temp.renameTo(file)) {
            temp.delete();
            throw new IOException("Cannot write " + file);
        }
    }
}
