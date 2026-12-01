package local.jiege.hook.filllight;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;

/**
 * The 拍前决策 half of the fill light: watches the camera's own face detection and shows a small
 * pill while a face is in frame, so the user knows the fill will engage before they press the
 * shutter.
 *
 * <p>The camera surfaces its Camera2 face statistics through
 * {@code com.oplus.camera.feature.facedetect.view.FaceView.h(Face)}, called once per detected
 * face per detection frame. Absence of calls means no face, so recency -- not a reset -- decides
 * whether a face is currently visible.
 */
final class FillLightFaces {
    private static final String TAG = "FillLight";
    private static final String FACE_VIEW = "com.oplus.camera.feature.facedetect.view.FaceView";
    /** A face stops being reported the moment it leaves the frame; allow a few dropped frames. */
    private static final long FACE_TTL_MS = 2000L;
    private static final long PILL_CHECK_MS = 2200L;

    private static volatile boolean installed;
    private static volatile long lastFaceAt;
    private static volatile TextView pill;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private FillLightFaces() {}

    static void install(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        try {
            Class<?> faceView = XposedHelpers.findClass(FACE_VIEW, classLoader);
            XposedBridge.hookAllMethods(faceView, "h", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof View)) return;
                    lastFaceAt = System.currentTimeMillis();
                    ensurePill((View) param.thisObject);
                    updatePill(true);
                    main.removeCallbacksAndMessages(null);
                    main.postDelayed(() -> updatePill(false), PILL_CHECK_MS);
                }
            });
            Log.i(TAG, "face probe installed on " + FACE_VIEW);
        } catch (Throwable error) {
            Log.e(TAG, "face probe unavailable", error);
        }
    }

    /** True when the camera reported a face recently (used to gate the still render). */
    static boolean faceRecently() {
        return System.currentTimeMillis() - lastFaceAt < FACE_TTL_MS + 4000L;
    }

    private static void ensurePill(View faceView) {
        TextView existing = pill;
        if (existing != null) {
            // The camera rebuilds its view tree on mode switches; re-home on the live root.
            if (existing.getParent() != null) return;
            pill = null;
        }
        View root = faceView.getRootView();
        if (!(root instanceof FrameLayout)) return;
        main.post(() -> {
            try {
                FrameLayout rootLayout = (FrameLayout) faceView.getRootView();
                TextView label = new TextView(rootLayout.getContext());
                label.setText("人脸补光");
                label.setTextColor(Color.WHITE);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                label.setTypeface(Typeface.DEFAULT_BOLD);
                label.setGravity(Gravity.CENTER);
                int h = dp(26, rootLayout);
                int pad = dp(10, rootLayout);
                label.setPadding(pad, 0, pad, 0);
                GradientDrawable background = new GradientDrawable();
                background.setCornerRadius(h / 2f);
                background.setColor(0x99000000);
                label.setBackground(background);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, h);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.leftMargin = dp(16, rootLayout);
                lp.topMargin = dp(56, rootLayout);
                label.setAlpha(0f);
                label.setVisibility(View.GONE);
                rootLayout.addView(label, lp);
                pill = label;
                updatePill(true);
            } catch (Throwable error) {
                Log.e(TAG, "pill add failed", error);
            }
        });
    }

    private static void updatePill(boolean faceSeen) {
        TextView label = pill;
        if (label == null) return;
        boolean want = Settings.get(local.jiege.settings.ModuleSettings.AI_FILL_LIGHT)
                && faceSeen && System.currentTimeMillis() - lastFaceAt < FACE_TTL_MS;
        main.post(() -> {
            TextView view = pill;
            if (view == null || view.getParent() == null) return;
            if (want) {
                if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
                if (view.getAlpha() < 1f) view.animate().alpha(1f).setDuration(180).start();
            } else if (view.getAlpha() > 0f) {
                view.animate().alpha(0f).setDuration(180)
                        .withEndAction(() -> view.setVisibility(View.GONE)).start();
            }
        });
    }

    private static int dp(int value, View host) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }
}
