package local.jiege.hook.natural;

import java.util.Iterator;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Normal-photo "natural" edit of the stock conf_tuning_params.json: turns the AI detail
 * enhancement off, sets the strengths of the local contrast enhancement (LCE) to zero, and the
 * high-zoom LDR contrast scales (10x and above, 200M) to 1. The result is served to
 * the camera algorithms in place of the ODM file (native side: natural_mode.cpp).
 *
 * The section layouts differ between models. On the X9 Ultra the AI detail block is enabled by its
 * sub-weights alone and the LCE / high-zoom keys live in TMCParamsSet. On the X8 Ultra
 * (PKJ110) EnhanceNetParamsSet carries its own "configEnhanceNetParamsEnable" switch, and the
 * library skips the whole block when that is 0 (libOPAlgoCamHybridRaw.so, the reader of the key
 * branches straight to the return), so zeroing the weights there is not enough - the switch has to
 * go to 0 as well. X8U's TMCParamsSet has no lceStrength / highZoomLceContrastParam at all
 * (only faceBackContrastScale, low20XcontrastScale, high20XcontrastScale, SatuColorScale and
 * HiZoomGtmScale), so those two edits are no-ops on that model; they are kept for the X9 Ultra.
 *
 * The five scalars X8U does have are not a substitute: they are read by the JDD weight updater and
 * the tele weight maps (ProProcessWeightMapsTele2F/3F), not by the LCE stage, and setting them to
 * 3 on device moves the JPEG by less than the shot-to-shot lighting drift. See docs/NATURAL.md.
 */
final class NaturalConfig {
    /** Sections holding the EnhanceNet (AI detail) blend weights. */
    private static final String[] ENHANCE_SECTIONS = {"EnhanceNetParamsSet", "EnhanceNetJDDGANParamsSet"};
    private static final Pattern ENHANCE_WEIGHT = Pattern.compile(".*(BlendWeight|MaskWeight)$");
    /** X8U: the block's own switch; the library skips every weight when it is 0. */
    private static final String ENHANCE_ENABLE = "configEnhanceNetParamsEnable";
    /** Section with the hair USM and the LCE strengths. */
    private static final String TMC_SECTION = "TMCParamsSet";
    private static final Pattern USM_STRENGTH = Pattern.compile("usmStrength(1X|3X)");
    private static final Pattern LCE_STRENGTH = Pattern.compile("lceStrength(Face)?");
    private static final String[] TELE_CONTRAST = {"highZoomLceContrastParam", "hightZoom200MLceParm"};

    private NaturalConfig() {}

    /** Returns the stock json with the selected features turned off. */
    static String apply(String stockJson, boolean noAiDetail, boolean noLce, boolean noTeleContrast) throws JSONException {
        JSONObject root = new JSONObject(stockJson);
        if (noAiDetail) {
            for (String section : ENHANCE_SECTIONS) {
                JSONObject node = root.optJSONObject(section);
                // X8U: the switch gates the whole block before any weight is read.
                if (node != null && node.has(ENHANCE_ENABLE)) node.put(ENHANCE_ENABLE, 0);
                zeroMatching(node, ENHANCE_WEIGHT);
            }
            zeroMatching(root.optJSONObject(TMC_SECTION), USM_STRENGTH);
        }
        if (noLce) {
            zeroMatching(root.optJSONObject(TMC_SECTION), LCE_STRENGTH);
        }
        JSONObject tmc = root.optJSONObject(TMC_SECTION);
        if (noTeleContrast && tmc != null) {
            for (String name : TELE_CONTRAST) {
                JSONArray scales = tmc.optJSONArray(name);
                if (scales == null) continue;
                JSONArray flat = new JSONArray();
                for (int i = 0; i < scales.length(); i++) flat.put(1.0);
                tmc.put(name, flat);
            }
        }
        return root.toString();
    }

    /** Zeroes every value, at any depth, whose key matches. */
    private static void zeroMatching(Object node, Pattern key) throws JSONException {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                Object value = object.get(name);
                if (key.matcher(name).matches()) {
                    object.put(name, zeroed(value));
                } else {
                    zeroMatching(value, key);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) {
                zeroMatching(array.get(i), key);
            }
        }
    }

    private static Object zeroed(Object value) throws JSONException {
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            JSONArray result = new JSONArray();
            for (int i = 0; i < array.length(); i++) {
                result.put(zeroed(array.get(i)));
            }
            return result;
        }
        return value instanceof Integer || value instanceof Long ? (Object) 0 : (Object) 0.0;
    }
}
