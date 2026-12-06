package local.jiege.settings;

import java.util.Map;

/** Shared Leica 63-step Kelvin ladder (2000..13100 K) and WB settings helpers for M9, M240-P, and M10-R. */
public final class LeicaWb {
    public static final int[] KELVIN_STEPS = {
        2000, 2100, 2200, 2300, 2400, 2500, 2600, 2700, 2800, 2900, 3000,
        3100, 3200, 3300, 3400, 3500, 3600, 3700, 3800, 3900, 4000, 4100,
        4200, 4300, 4400, 4500, 4600, 4700, 4800, 4900, 5000, 5200, 5400,
        5600, 5800, 6000, 6200, 6400, 6600, 6800, 7000, 7200, 7400, 7600,
        7800, 8000, 8300, 8600, 8900, 9200, 9500, 9800, 10100, 10400, 10700,
        11000, 11300, 11600, 11900, 12200, 12500, 12800, 13100,
    };
    public static final int DEFAULT_KELVIN_INDEX = 31;   // 5200 K

    private LeicaWb() {}

    public static int kelvinAt(int index) {
        int clamped = Math.max(0, Math.min(KELVIN_STEPS.length - 1, index));
        return KELVIN_STEPS[clamped];
    }

    static MasterStyle.Param kelvinParam(String key) {
        return new MasterStyle.Param(
            "wb_kelvin", key, "手动色温", " K", 1, 0, KELVIN_STEPS.length - 1, DEFAULT_KELVIN_INDEX,
            "", 1);
    }

    static MasterStyle.Param[] concat(MasterStyle.Param[] base, MasterStyle.Param extra) {
        MasterStyle.Param[] out = java.util.Arrays.copyOf(base, base.length + 1);
        out[base.length] = extra;
        return out;
    }

    static MasterStyle.Param[] withKelvin(MasterStyle.Param[] base, MasterStyle.IntLookup selections,
                                            MasterStyle.Choice wb, MasterStyle.Param kelvin) {
        return "kelvin".equals(wb.id(selections)) ? concat(base, kelvin) : base;
    }

    static void putSettings(Map<String, Float> out, MasterStyle.IntLookup selections,
                            MasterStyle.Choice wb, MasterStyle.Choice preset, MasterStyle.Param kelvin) {
        String id = wb.id(selections);
        float mode = "preset".equals(id) ? 1f : "auto".equals(id) ? 2f : "kelvin".equals(id) ? 3f : 0f;
        out.put("wb", mode);
        if ("preset".equals(id)) {
            out.put("wb_preset", (float) preset.indexOf(selections));
        } else if ("kelvin".equals(id)) {
            int idx = Math.max(0, Math.min(KELVIN_STEPS.length - 1, selections.get(kelvin.key)));
            out.put("wb_kelvin", (float) kelvinAt(idx));
        }
    }
}
