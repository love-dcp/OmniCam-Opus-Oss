package local.jiege.hook.master;

/**
 * The master dial's own 3D table.
 *
 * <p>The stock path hands {@code CombineLutHelper.process} a pair of tone / saturation values and
 * the native side answers with a 64^3 table assembled from nine fixed {@code SC16Lut} cards --
 * saturation x contrast, three steps each. On this device those nine cards only ever flatten and
 * desaturate: dialled to +74 the wood went from S=132.6 to S=60.2, and dialled to -71 it landed at
 * S=43.9 with the frame a stop darker. There is no direction that adds colour, because the colour
 * dimension of the dial lives in {@code ipusdk.PaletteColorTable}, which the X8U camera does not
 * ship.
 *
 * <p>So the table is built here instead. Same array shape (64^3, interleaved
 * {@code ((b*64 + g)*64 + r)*3 + c}) so the shader and {@link MasterStill} both take it unchanged.
 *
 * <p>Two things had to be got right, both learned the hard way on the device:
 *
 * <ul>
 *   <li><b>The lift is weighted into the midtones only.</b> A gamma -- even one applied to
 *       luminance rather than per channel -- has its steepest slope in the shadows, so a positive
 *       tone doubled the darkest values and laid a grey veil over the whole frame. The weight here
 *       is zero below luma 0.05 and full by 0.35, which keeps black black.
 *   <li><b>The three channels always share one factor.</b> Clipping them one at a time is what
 *       turned a lifted highlight white and dragged the frame's colour down with it.
 * </ul>
 */
final class PaletteTable {
    static final int SIDE = 64;
    private static final int POINTS = SIDE * SIDE * SIDE;

    /** Full tone range at +100 lifts the midtones by about two thirds of a stop. */
    private static final float TONE_GAIN = 0.65f;
    /** Full saturation range at +100 adds half again as much chroma. */
    private static final float CHROMA_GAIN = 150f;

    private static int cachedTone = Integer.MIN_VALUE;
    private static int cachedSaturation = Integer.MIN_VALUE;
    private static float[] cached;

    private PaletteTable() {
    }

    /**
     * The table for one dial position, or null at 0/0 where the camera's own identity table is
     * already right and rebuilding only costs a frame.
     */
    static synchronized float[] build(int tone, int saturation) {
        if (tone == 0 && saturation == 0) return null;
        if (tone == cachedTone && saturation == cachedSaturation && cached != null) return cached;
        float gain = tone / 100f * TONE_GAIN;
        float chroma = 1f + saturation / CHROMA_GAIN;
        float[] table = new float[POINTS * 3];
        int at = 0;
        for (int b = 0; b < SIDE; b++) {
            float bv = b / (float) (SIDE - 1);
            for (int g = 0; g < SIDE; g++) {
                float gv = g / (float) (SIDE - 1);
                for (int r = 0; r < SIDE; r++, at += 3) {
                    float rv = r / (float) (SIDE - 1);
                    float luma = 0.2126f * rv + 0.7152f * gv + 0.0722f * bv;
                    // The bell keeps both ends fixed -- 0 stays 0, 1 stays 1 -- and the weight keeps
                    // the shadows out of it entirely, which is what the veil was.
                    float weight = smooth(0.05f, 0.35f, luma);
                    float target = luma + gain * luma * (1f - luma) * weight;
                    float scale = luma > 0.0005f ? target / luma : 0f;
                    float r1 = rv * scale;
                    float g1 = gv * scale;
                    float b1 = bv * scale;
                    float lift = 0.2126f * r1 + 0.7152f * g1 + 0.0722f * b1;
                    table[at] = clamp(lift + (r1 - lift) * chroma);
                    table[at + 1] = clamp(lift + (g1 - lift) * chroma);
                    table[at + 2] = clamp(lift + (b1 - lift) * chroma);
                }
            }
        }
        cachedTone = tone;
        cachedSaturation = saturation;
        cached = table;
        return table;
    }

    /** 0 below {@code from}, 1 above {@code to}, smoothstep between. */
    private static float smooth(float from, float to, float value) {
        float t = (value - from) / (to - from);
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
    }

    private static float clamp(float value) {
        return value < 0f ? 0f : (value > 1f ? 1f : value);
    }
}
