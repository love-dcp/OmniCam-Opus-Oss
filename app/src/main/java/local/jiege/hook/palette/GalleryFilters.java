package local.jiege.hook.palette;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Log;
import local.jiege.hook.filters.FilterCore;
import local.jiege.hook.filters.FilterEntry;
import local.jiege.hook.filters.FilterScope;

/**
 * Gallery process: the module's filters in the photo editor's filter / colour style lists.
 *
 * The gallery lists the camera unit SDK's filter groups (FilterGroupManager, from the jar
 * GalleryColorPalette loads). After the SDK fills them, the default catalog entries are appended:
 * normal entries to the common group, master entries to the master group. The name is the entry
 * title (the gallery shows a plain name as it is; "R.string.x" names are its own resources).
 * Imported LUTs live in the camera's data and are left out, as is any entry whose LUT is not in
 * the shared LUT folders. Appending keeps the stock indices, which watermarks refer to.
 */
final class GalleryFilters {
    private static final String TAG = "GalleryFilters";
    private static final String MANAGER = "com.oplus.ocs.camera.ipusdk.processunit.filter.list.FilterGroupManager";
    private static final String[] LUT_DIRS = {"/odm/etc/camera/meishe_lut/", "/odm/etc/camera/filters_lut/"};

    private GalleryFilters() {}

    static void install(ClassLoader loader) {
        if (DeviceProfile.usesOfficialPalette()) {
            // 300 的 PaletteColorTable / PaletteSeekbarColorTable 是官方实现。
            // 继续追加模块自己的滤镜条目，但不接管这两张颜色表，也不注入
            // X9U 的 seekbar 配色。
            Log.i(TAG, "PKJ300 官方颜色表不做兼容接管，仅追加模块滤镜");
        } else {
            hookPaletteTables(loader);
        }
        try {
            final Class<?> manager = XposedHelpers.findClass(MANAGER, loader);
            XposedHelpers.findAndHookMethod(manager, "init", android.content.Context.class, boolean.class, boolean.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    int normal = append(XposedHelpers.getStaticObjectField(manager, "sFilterGroup"), FilterScope.NORMAL);
                    int master = append(XposedHelpers.getStaticObjectField(manager, "sProFilterGroup"), FilterScope.MASTER);
                    Log.i(TAG, "gallery filters added: normal " + normal + ", master " + master);
                    masterTypes = typesOf(XposedHelpers.getStaticObjectField(manager, "sProFilterGroup"));
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "gallery filter hook failed", error);
        }
    }

    private static volatile Set<String> masterTypes = Collections.emptySet();

    /** The type ids of the master group as the editor lists them; empty before the SDK filled it. */
    static Set<String> masterTypes() {
        return masterTypes;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> typesOf(Object group) {
        return new HashSet<>((List<String>) XposedHelpers.getObjectField(group, "mBackTypeList"));
    }

    @SuppressWarnings("unchecked")
    private static int append(Object group, FilterScope scope) {
        int added = 0;
        try {
            List<String> types = (List<String>) XposedHelpers.getObjectField(group, "mBackTypeList");
            int seen = 0, disabled = 0, noLut = 0, present = 0;
            for (FilterEntry entry : FilterCore.get(scope).entries()) {
                seen++;
                if (!entry.enabled || entry.masterOnly || entry.source == FilterEntry.Source.IMPORTED) { disabled++; continue; }
                if (!lutExists(entry.id)) { noLut++; continue; }
                registerPalette(entry.id);
                if (types.contains(entry.id)) { present++; continue; }
                String name = entry.title != null ? entry.title : "R.string." + entry.nameResource;
                XposedHelpers.callMethod(group, "addBack", entry.id, name);
                added++;
            }
            Log.i(TAG, "gallery " + scope + " catalog: seen " + seen + ", disabled " + disabled
                + ", no LUT " + noLut + ", already listed " + present + ", added " + added);
        } catch (Throwable error) {
            Log.e(TAG, "gallery " + scope + " filters failed", error);
        }
        return added;
    }

    private static final Set<String> moduleTypes = Collections.synchronizedSet(new HashSet<>());

    private static void registerPalette(String type) {
        moduleTypes.add(type);
    }

    /**
     * The editor opens the palette panel only for types in the SDK's colour tables (hasPalette, get);
     * the tables are fixed maps without the module's filters, so a module filter is answered with the
     * default row of the table - that row is what the panel and its seek bar are drawn from.
     *
     * <p>On the system SDK that is all it takes: the palette on a module filter then behaves like the
     * one on a stock filter (measured 2026-12-07). The red frames seen earlier came from the staged
     * SDK, not from this row - with that loader replaced every filter went red whether it had a row
     * of its own or not.
     *
     * <p>{@code persist.omnicam.modulepalette=0} takes the palette away from module filters again.
     */
    private static void hookPaletteTables(ClassLoader loader) {
        String base = "com.oplus.ocs.camera.ipusdk.processunit.filter.palette.";
        for (String table : new String[] {"PaletteColorTable", "PaletteSeekbarColorTable"}) {
            final boolean seekbarTable = "PaletteSeekbarColorTable".equals(table);
            try {
                Class<?> cls = XposedHelpers.findClass(base + table, loader);
                XposedHelpers.findAndHookMethod(cls, "get", String.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        String key = (String) param.args[0];
                        if (seekbarTable) {
                            diagnoseSeekbarQuery(cls, key, param.getResult());
                            Object x9uRow = X9uSeekbarColors.rowFor(key, loader);
                            if (x9uRow != null) {
                                Object noneRow;
                                try {
                                    noneRow = XposedHelpers.getStaticObjectField(cls, "RECIPE_NONE");
                                } catch (Throwable error) {
                                    noneRow = null;
                                }
                                Object current = param.getResult();
                                if (current == null || current == noneRow) param.setResult(x9uRow);
                                return;
                            }
                        }
                        if (param.getResult() != null || !moduleTypes.contains(key)) return;
                        if (!modulePalette()) return;
                        param.setResult(XposedHelpers.callStaticMethod(cls, "get", "default"));
                    }
                });
                if ("PaletteColorTable".equals(table)) {
                    XposedHelpers.findAndHookMethod(cls, "hasPalette", String.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (moduleTypes.contains(param.args[0]) && modulePalette()) {
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    });
                }
            } catch (Throwable error) {
                Log.e(TAG, "palette table hook " + table, error);
            }
        }
    }

    /** Whether a module filter is answered with the SDK's default palette row (see hookPaletteTables). */
    private static boolean modulePalette() {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class, String.class)
                .invoke(null, "persist.omnicam.modulepalette", "1");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return true;
        }
    }

    /**
     * Logs the seek-bar keys the editor actually queries, once per distinct key (capped). This is
     * the ground truth for the X9U colour-row replacement: if the applied row never shows up in
     * the panel, this says whether the query key, the SDK row or the hook itself missed.
     */
    private static final java.util.Set<String> SEEKBAR_DIAG_KEYS =
        java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private static void diagnoseSeekbarQuery(Class<?> table, String key, Object result) {
        if (SEEKBAR_DIAG_KEYS.size() >= 50) return;
        if (!SEEKBAR_DIAG_KEYS.add(String.valueOf(key))) return;
        Object noneRow;
        try {
            noneRow = XposedHelpers.getStaticObjectField(table, "RECIPE_NONE");
        } catch (Throwable error) {
            noneRow = null;
        }
        String state = result == null ? "null"
            : result == noneRow ? "RECIPE_NONE"
            : "row " + result.getClass().getSimpleName();
        Log.i(TAG, "seek-bar query: " + key + " -> " + state);
    }

    private static boolean lutExists(String type) {
        for (String dir : LUT_DIRS) {
            if (new File(dir + type).isFile()) return true;
        }
        return false;
    }
}
