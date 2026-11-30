package local.jiege.hook.aicomposition;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * Keeps the AI composition entry in the right-hand column.
 *
 * <p>The entry is placed by position, the column buttons of the master mode are not: master mode puts
 * the filter entry at 936-1032, and the entry is put at the same place, so the column reads straight.
 * POP mode moves its own two side buttons inwards — the soft light entry is translated to 884-980 —
 * and the entry stays at 936-1032, which leaves it hanging 52 px closer to the edge than the icon
 * under it, and 20 px outside the column's own edge.
 *
 * <p>Rather than hard-code that 52 px, every frame the entry measures the column button it stands
 * above and moves itself onto the same centre x. The move is only made while both are at rest: if the
 * column has moved since the last frame (a panel slides it) or the entry has been moved by someone
 * else (its own show/hide animation), the frame is skipped and the pair is re-synchronised, so the
 * two animations do not fight.
 */
public final class CompositionEntryColumn {
    private static final String TAG = "CompositionColumn";
    private static final String BUTTON = "com.oplus.camera.feature.aicomposition.view.AICompositionEnterButton";
    /** The resource name stem every button of the right-hand column carries. */
    private static final String COLUMN = "camera_menu_right_enter_button";
    /** Centre difference below this many pixels is the same column. */
    private static final float SLACK_PX = 0.5f;

    private static final Map<View, Attached> attached = Collections.synchronizedMap(new WeakHashMap<>());

    private CompositionEntryColumn() {}

    public static void installCamera(ClassLoader classLoader) {
        Log.guard(TAG, "entry", () -> XposedHelpers.findAndHookMethod(BUTTON, classLoader,
            "onAttachedToWindow", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    attach((View) param.thisObject);
                }
            }));
    }

    private static void attach(View entry) {
        if (!Settings.get(ModuleSettings.AI_COMPOSITION_CLOUD)) return;
        try {
            ViewParent parent = entry.getParent();
            if (!(parent instanceof ViewGroup)) return;
            if (attached.containsKey(entry)) return;
            Attached state = new Attached(entry, (ViewGroup) parent);
            attached.put(entry, state);
            entry.getViewTreeObserver().addOnPreDrawListener(state);
            entry.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) {}

                @Override public void onViewDetachedFromWindow(View view) {
                    view.removeOnAttachStateChangeListener(this);
                    detach(view);
                }
            });
            Log.i(TAG, "attached");
        } catch (Throwable error) {
            Log.e(TAG, "attach failed", error);
        }
    }

    private static void detach(View entry) {
        Attached state = attached.remove(entry);
        if (state == null) return;
        ViewTreeObserver observer = entry.getViewTreeObserver();
        if (observer.isAlive()) observer.removeOnPreDrawListener(state);
    }

    /** The entry view on screen, or null while there is none. */
    static View entry() {
        synchronized (attached) {
            for (View view : attached.keySet()) {
                if (view.isShown()) return view;
            }
        }
        return null;
    }

    /** One entry view, kept on the column of the button it stands above. */
    private static final class Attached implements ViewTreeObserver.OnPreDrawListener {
        private final View entry;
        private final ViewGroup parent;
        /** The translation this hook has set, NaN until it has set one. */
        private float applied = Float.NaN;
        /** The reference centre seen on the previous frame, NaN before the first frame. */
        private float lastRef = Float.NaN;
        /** Whether the last report was a move, so a settled column is logged once. */
        private boolean moved;

        Attached(View entry, ViewGroup parent) {
            this.entry = entry;
            this.parent = parent;
        }

        @Override public boolean onPreDraw() {
            try {
                frame();
            } catch (Throwable error) {
                Log.e(TAG, "align failed", error);
            }
            return true;
        }

        private void frame() {
            if (entry.getWidth() <= 0 || !entry.isShown()) return;
            View reference = reference();
            if (reference == null) return;
            float refX = reference.getX() + reference.getWidth() / 2f;
            if (Float.isNaN(lastRef) || Math.abs(refX - lastRef) > SLACK_PX) {
                // Column at rest only: while it slides, its own animation is the truth.
                lastRef = refX;
                return;
            }
            float current = entry.getTranslationX();
            if (!Float.isNaN(applied) && Math.abs(current - applied) > SLACK_PX) {
                // Moved by the camera since the last frame (show/hide): drop our bid and follow the column again.
                applied = current;
                return;
            }
            float delta = refX - (entry.getX() + entry.getWidth() / 2f);
            if (Math.abs(delta) <= SLACK_PX) {
                if (moved) Log.i(TAG, "in column");
                moved = false;
                return;
            }
            applied = current + delta;
            entry.setTranslationX(applied);
            Log.i(TAG, "moved " + Math.round(delta) + " px onto the column");
            moved = true;
        }

        /** The visible column button standing nearest the entry, or null while there is none. */
        private View reference() {
            View best = null;
            float bestGap = Float.MAX_VALUE;
            float entryY = entry.getY() + entry.getHeight() / 2f;
            for (int i = 0; i < parent.getChildCount(); i++) {
                View child = parent.getChildAt(i);
                if (child == entry || child.getWidth() <= 0 || child.getVisibility() != View.VISIBLE
                    || !child.isShown() || !isColumn(child)) continue;
                float gap = Math.abs(child.getY() + child.getHeight() / 2f - entryY);
                if (gap < bestGap) {
                    bestGap = gap;
                    best = child;
                }
            }
            return best;
        }

        private boolean isColumn(View child) {
            int id = child.getId();
            if (id == 0) return false;
            try {
                return child.getResources().getResourceEntryName(id).startsWith(COLUMN);
            } catch (Throwable notAResource) {
                return false;
            }
        }
    }
}
