package local.jiege.hook;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import local.jiege.hook.common.CameraLogMirror;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.gl.InverseMaskGuard;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.aicomposition.AiComposition;
import local.jiege.hook.aicomposition.CompositionEntryColumn;
import local.jiege.hook.capture.CaptureDumps;
import local.jiege.hook.capture.MemoryGate;
import local.jiege.hook.filterpanel.LegacyFilterPanel;
import local.jiege.hook.filters.FilterGroupInjector;
import local.jiege.hook.filters.FilterCards;
import local.jiege.hook.filters.FilterLabels;
import local.jiege.hook.gr.GrPort;
import local.jiege.hook.gallery.AddressNavigation;
import local.jiege.hook.gallery.BatchWatermark;
import local.jiege.hook.gallery.GalleryLogoCandidates;
import local.jiege.hook.gallery.GalleryCameraMoreGroup;
import local.jiege.hook.gallery.GalleryMoreSeries;
import local.jiege.hook.watermark.FilmFrame;
import local.jiege.hook.gallery.GallerySortSize;
import local.jiege.hook.gallery.VideoEditorOver4k;
import local.jiege.hook.gallery.VideoOliveDuration;
import local.jiege.hook.gallery.WatermarkSeriesUnlock;
import local.jiege.hook.preview.ProFocusPeaking;
import local.jiege.hook.preview.ViewfinderHdr;
import local.jiege.settings.ModuleSettings;
import local.jiege.hook.guard.UnmountedGuard;
import local.jiege.hook.highpixel.HighPixel200mFace;
import local.jiege.hook.highpixel.HighPixelEffects;
import local.jiege.hook.highpixel.HighPixelSupport;
import local.jiege.hook.launch.KeyLaunchMode;
import local.jiege.hook.masterfilter.MasterFilterCompletion;
import local.jiege.hook.mastercolor.MasterColor;
import local.jiege.hook.masterlut.MasterContrast;
import local.jiege.hook.masterlut.ModuleEffects;
import local.jiege.hook.masterlut.MasterLutSlots;
import local.jiege.hook.modestate.ModeStateSplit;
import local.jiege.hook.modestate.ProParamsSplit;
import local.jiege.hook.natural.NaturalMode;
import local.jiege.hook.palette.GalleryColorPalette;
import local.jiege.hook.photozoom.PhotoIzoom;
import local.jiege.hook.pop.PopPort;
import local.jiege.hook.quickruler.QuickRuler;
import local.jiege.hook.seamless.SeamlessBlurGuard;
import local.jiege.hook.shutter.CameraSoundForced;
import local.jiege.hook.shutter.ShutterSound;
import local.jiege.hook.shutter.ShutterSoundChoice;
import local.jiege.hook.softlight.SoftLight;
import local.jiege.hook.tilt.TiltShiftCapture;
import local.jiege.hook.tilt.TiltShiftSave;
import local.jiege.hook.unlock25mp.Unlock25mp;
import local.jiege.hook.watermark.ModelSpoof;
import local.jiege.hook.watermark.VideoWatermarkGuard;
import local.jiege.hook.watermark.WatermarkHooks;
import local.jiege.hook.xpan.XpanLivePhoto;
import local.jiege.hook.xpan.XpanViewfinderClean;
import local.jiege.hook.video.LogLut;
import local.jiege.hook.video.OpenGateFps;
import local.jiege.hook.video.OpenGateLenses;
import local.jiege.hook.video.OpenGateX8u;
import local.jiege.hook.video.VideoFilterHighSpec;
import local.jiege.hook.x10.PaletteFeatureSwitch;
import local.jiege.hook.x10.X10FilterPort;

/**
 * LSPosed entry (assets/xposed_init). The native part is libjiege_native.so, declared in
 * assets/native_init.
 *
 * Obfuscated camera and gallery code is reached through Symbols (fingerprints in
 * assets/symbols.json), resolved once per app build before any feature installs.
 *
 * Features:
 *   filters       filter catalogs, normal and master scope managed apart; group injection
 *   filterpanel   long press on the master card / palette entry opens the stock filter strip
 *   gr            Ricoh GR port (camera + gallery watermark)
 *   mastercolor   master mode colour: live look tables (HNCS, Lumix, film, ...) in place of the stock master LMT
 *   pop           POP (retro camera) port and POP high pixel
 *   x10           X10 filters and palette
 *   palette       palette editing in the gallery photo editor
 *   gallery       gallery photo details: the address opens a map app; hasselblad / LUMO / GR watermarks for every photo;
 *                 batch watermark add / undo from the multi-select menu
 *   highpixel     哈苏超清 (high pixel mode) filters and palette entries
 *   guard         camera / gallery without the module's /odm files: features off, GR / POP not reopened
 *   tilt          tilt-shift capture algorithm in the saved photo
 *   seamless      guard for the seamless-UI blur bitmap (front POP thumbnail crash)
 *   masterfilter  master filter completion (extra LUTs, neon glow, Portra halation)
 *   shutter       shutter sound in silent / vibrate mode, own shutter volume (camera + system)
 *   modestate     flash and live photo state per mode
 *   video         normal filters at 4K / 60fps in normal video; OpenGate offers 24/30fps and no 10x lens
 *   launch        quick launch key opens a chosen mode
 *   aicomposition AI 灵感构图 from the system AI unit's cloud ability, gyroscope tracking
 *   quickruler    quick EV ruler above the filter entry button in the master and Ricoh viewfinder
 *   natural       natural photo mode: AI detail enhancement and LCE off, extra softening (tuning json, tone transfer)
 */
public final class ModuleEntry implements IXposedHookLoadPackage, IXposedHookZygoteInit {
    private static final String CAMERA = "com.oplus.camera";
    private static final String GALLERY = "com.coloros.gallery3d";
    /** System framework (system_server) scope. */
    private static final String SYSTEM = "android";

    @Override public void initZygote(StartupParam param) {
        Symbols.setModulePath(param.modulePath);
    }

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam param) {
        ClassLoader classLoader = param.classLoader;
        if (SYSTEM.equals(param.packageName)) {
            CameraSoundForced.installSystem(classLoader);
            BatchWatermark.installSystem(classLoader);
        } else if (GALLERY.equals(param.packageName)) {
            Symbols.install("gallery", classLoader, param.appInfo.sourceDir, param.appInfo.dataDir);
            AddressNavigation.installGallery(classLoader);
            VideoOliveDuration.installGallery(classLoader);
            VideoEditorOver4k.installGallery(classLoader);
            if (!UnmountedGuard.filesMounted()) {
                UnmountedGuard.installGallery();
                return;
            }
            System.loadLibrary("jiege_native");
            GalleryColorPalette.installGallery(classLoader);
            WatermarkHooks.installGallery(classLoader);
            WatermarkSeriesUnlock.installGallery(classLoader);
            BatchWatermark.installGallery(classLoader);
            GalleryLogoCandidates.installGallery();
            GalleryMoreSeries.installGallery(classLoader);
            Log.guard("PhocusWatermark", "phocus watermark", () -> local.jiege.hook.watermark.PhocusWatermark.installGallery(classLoader));
            GalleryCameraMoreGroup.installGallery();
            GallerySortSize.installGallery(classLoader);
            Log.guard("LeicaWatermark", "leica watermark", () -> local.jiege.hook.watermark.LeicaWatermark.installGallery(classLoader));
        } else if (CAMERA.equals(param.packageName)) {
            // Without the module's /odm files the native hooks would feed the stock libraries the
            // ported POP settings and LUTs, so the guard decides first.
            if (!UnmountedGuard.filesMounted()) {
                Log.guard("Symbols", "symbols", () -> Symbols.install("camera", classLoader, param.appInfo.sourceDir, param.appInfo.dataDir));
                UnmountedGuard.installCamera(classLoader);
                return;
            }
            // Device specific subset: the tilt-shift rows, the OpenGate UI layer and the 200MP
            // decision copy only exist on the X9 Ultra (see docs/X8U.md). Everything else installs
            // on both, and the ones that cannot resolve their X9 Ultra library symbols leave a
            // line in the log instead of taking the rest of the feature list down with them.
            boolean x9u = DeviceProfile.isPma110();
            Log.i("ModuleEntry", "device profile " + DeviceProfile.name() + (x9u ? ", full feature set" : ", X8U subset"));
            // LSPosed calls native_init when this library is loaded; it must be registered before
            // the camera loads libAlgoInterface / libBasicTone*, so it goes before the features.
            System.loadLibrary("jiege_native");
            Log.guard("CaptureDumps", "capture dumps", () -> CaptureDumps.installCamera());
            Symbols.install("camera", classLoader, param.appInfo.sourceDir, param.appInfo.dataDir);
            Log.guard("ViewfinderHdr", "viewfinder hdr", () -> ViewfinderHdr.installCamera());
            // Screen fill light crash guard: stock GLES20Canvas.r0 dereferences the inverse-mask
            // shader without a null check, and on this device its build gate answers false, so
            // POP front selfie with the flash fill light open crashed the GL thread. See the
            // class comment for the 2026-12-11 23:03 crash proof (docs/X8U.md).
            Log.guard("InverseMask", "inverse mask guard", () -> InverseMaskGuard.install(classLoader));
            Log.guard("ProFocusPeaking", "pro focus peaking", () -> ProFocusPeaking.installCamera(classLoader));
            Log.guard("PopPort", "POP port", () -> PopPort.installCamera(classLoader, CAMERA.equals(param.processName)));
            Log.guard("FilmFrame", "instant film frame", () -> FilmFrame.install(classLoader, "/data/user/0/com.oplus.camera/files/jiege/more_series"));
            Log.guard("PhocusWatermark", "phocus watermark", () -> local.jiege.hook.watermark.PhocusWatermark.installCamera(
                    classLoader, local.jiege.hook.watermark.PhocusEngine.CAMERA_ASSET_DIR));
            Log.guard("FilterGroupInjector", "filter group injector", () -> FilterGroupInjector.installCamera(classLoader));
            Log.guard("X10FilterPort", "X10 filters", () -> X10FilterPort.installCamera(classLoader));
            Log.guard("LeicaWatermark", "leica watermark", () -> local.jiege.hook.watermark.LeicaWatermark.installCamera(
                    classLoader, local.jiege.hook.watermark.LeicaEngine.CAMERA_ASSET_DIR));
            Log.guard("FilterCards", "filter cards", () -> FilterCards.installCamera(classLoader));
            Log.guard("FilterLabels", "filter labels", () -> FilterLabels.installCamera(classLoader));
            // X8U: three feature keys the platform answers false, which is what keeps 哈苏超清 out
            // of the mode grid and the palette panel out of every mode. Both answers are made at
            // CameraConfig, the only place this build reads them (docs/X8U.md).
            // 调色盘: one switch for the three modes that have one here -- the module's dial in 大师
            // and the stock palette in 照片 / 人像. Off drops both install points, so the palette
            // keys keep their stock (false) answer and the dial is never built. HighPixelSupport
            // stays: 哈苏超清's filter row is ours and only its palette half follows the switch.
            final boolean palette = Settings.get(ModuleSettings.PALETTE);
            final boolean officialPalette = DeviceProfile.usesOfficialPalette();
            if (!palette) Log.i("ModuleEntry", "调色盘 off (" + ModuleSettings.PALETTE + "=false)");
            if (!x9u) {
                if (officialPalette) {
                    Log.i("ModuleEntry", "PKJ300 官方调色盘：跳过旧 PaletteFeatureSwitch / MasterPalette");
                }
                if (palette && !officialPalette) {
                    Log.guard("PaletteFeatureSwitch", "palette feature switch", () -> PaletteFeatureSwitch.installCamera(classLoader));
                }
                Log.guard("HighPixelSupport", "high pixel support", () -> HighPixelSupport.installCamera(classLoader));
                if (palette && !officialPalette) {
                    Log.guard("MasterPalette", "master palette", () -> local.jiege.hook.master.MasterPalette.installCamera(classLoader, Symbols.get()));
                }
            }
            Log.guard("HighPixelEffects", "high pixel filters", () -> HighPixelEffects.installCamera(classLoader));
            // Both models: payload_pkj110 carries the tilt_shift_mode rows and tools/patch_tilt_mfnr.py
            // writes the MFNR node into its decision tree, so the capture hooks apply on the X8 Ultra
            // as well. Each of the two hooks guards itself, so a missing class only costs that half.
            Log.guard("TiltShiftCapture", "tilt-shift capture", () -> TiltShiftCapture.installCamera(classLoader));
            // The capture engine on this build has no tilt-shift implementation at all (it reaches
            // for libCaptureBokeh.so, which the ODM does not ship), so the band used to be drawn on the
            // saved still instead. As of 3.2.02 that is off by default: the camera's own tilt capture
            // comes out in false colour, and a band on a broken frame is not worth shipping. The hook
            // stays installed so the route can be turned back on for another firmware
            // (persist.omnicam.tiltshift.blur=1).
            Log.guard("TiltShiftSave", "tilt-shift band", () -> TiltShiftSave.install(classLoader));
            Log.guard("SeamlessBlurGuard", "seamless blur guard", () -> SeamlessBlurGuard.installCamera(classLoader));
            // The shutter's own 648 MB free-RAM floor, which this build sits under most of the
            // time (the swap file alone holds 8 GB of the 12 GB). Ported from Muse r580.
            Log.guard("MemoryGate", "memory gate", () -> MemoryGate.installCamera(classLoader));
            Log.guard("FillLight", "ai fill light", () -> local.jiege.hook.filllight.FillLight.installCamera(classLoader));
            // The X9U's ordinary front-photo pipeline exposes the face more than portrait mode. With
            // every module hook off the saved selfie still carried the same red bias, so this small
            // front-only Cr correction belongs to the saved still, not to fill light or the palette.
            Log.guard("FrontSelfieSkin", "front selfie skin",
                () -> local.jiege.hook.selfie.FrontSelfieSkin.install(classLoader));
            Log.guard("KeyLaunchMode", "key launch mode", () -> KeyLaunchMode.installCamera(classLoader));
            Log.guard("CameraLog", "camera log mirror", () -> CameraLogMirror.install(classLoader));
            Log.guard("MasterFilterCompletion", "master filter completion", () -> MasterFilterCompletion.installCamera(classLoader));
            Log.guard("LegacyFilterPanel", "legacy filter panel", () -> LegacyFilterPanel.installCamera(classLoader));
            Log.guard("GrPort", "Ricoh GR port", () -> GrPort.installCamera(classLoader));
            Log.guard("WatermarkHooks", "watermark hooks", () -> WatermarkHooks.installCamera(classLoader));
            Log.guard("MasterColor", "master colour", () -> MasterColor.installCamera(classLoader));
            Log.guard("ShutterSound", "shutter sound", () -> ShutterSound.installCamera(classLoader));
            Log.guard("ShutterSound", "shutter sound choice", () -> ShutterSoundChoice.installCamera(classLoader));
            Log.guard("ShutterCount", "shutter count", () -> local.jiege.hook.shutter.ShutterCount.installCamera());
            Log.guard("ModeStateSplit", "mode state split", () -> ModeStateSplit.installCamera(classLoader));
            Log.guard("ProParamsSplit", "pro params split", () -> ProParamsSplit.installCamera(classLoader));
            Log.guard("VideoFilterHighSpec", "video filter high spec", () -> VideoFilterHighSpec.installCamera(classLoader));
            if (x9u) {
                OpenGateFps.installCamera(classLoader);
                OpenGateLenses.installCamera(classLoader);
            } else {
                // X8U: open gate is a feature-table answer here, not a sensor mode. Its rows and
                // UI layer patch do not exist on this build; OpenGateX8u only appends the option
                // to the resolution list and answers o9.h.p() true.
                Log.guard("OpenGate", "open gate", () -> OpenGateX8u.installCamera(classLoader));
                // Log LUT panel: the presenter's three gates all answer 0 on this build.
                Log.guard("LogLut", "log lut", () -> LogLut.installCamera(classLoader));
            }
            Log.guard("NaturalMode", "natural mode", () -> NaturalMode.installCamera(classLoader));
            // "关闭超长焦 AI 超分": on the X8 Ultra the stage-2 route hook has no symbol, but the
            // APS capture list still carries the upscale node from 20x on, and that list is editable
            // here. Guarded like the rest, so a build without ApsProcessor only costs this row.
            Log.guard("NaturalCapture", "natural capture",
                () -> local.jiege.hook.natural.NaturalCapture.installCamera(classLoader));
            // The native half of the softening only works where the HDRTransform library has the
            // TmcDownTransModule symbol and a 1e-7 immediate. X8U has neither, so the slider is
            // honoured on the saved still instead (plain photo mode only). Guarded, so a build
            // where the class is missing only costs that half.
            Log.guard("NaturalSoften", "natural soften", () -> local.jiege.hook.natural.NaturalSoftenSave.install(classLoader));
            Log.guard("Unlock25mp", "unlock 25mp", () -> Unlock25mp.installCamera(classLoader));
            // Photo in-sensor zoom: the session parameter the app never sets (ported from Muse r580).
            Log.guard("PhotoIzoom", "photo in-sensor zoom", () -> PhotoIzoom.installCamera(classLoader));
            if (x9u) HighPixel200mFace.installCamera(classLoader);
            Log.guard("ModelSpoof", "model spoof", () -> ModelSpoof.installCamera(classLoader));
            Log.guard("XpanLivePhoto", "xpan live photo", () -> XpanLivePhoto.installCamera(classLoader));
            Log.guard("XpanViewfinderClean", "xpan viewfinder clean", () -> XpanViewfinderClean.installCamera(classLoader));
            Log.guard("VideoWatermarkGuard", "video watermark guard", () -> VideoWatermarkGuard.installCamera(classLoader));
            Log.guard("SoftLight", "physical soft light", () -> SoftLight.installCamera(classLoader));
            // The module's own effect values (grain amount / size, contrast) are plain preferences
            // kept per preset, and the preset lifecycle they sit in is stock Java: neither depends on
            // the backend, so this installs on X8U as well. It supplies the ClassLoader the store
            // needs — without it the grain panel throws ClassNotFoundException on DataManager.
            Log.guard("ModuleEffects", "module effect values", () -> ModuleEffects.installCamera(classLoader));
            // The LUT slots live on the X9 BasicTone backend's class layout (+0xd48 / +0xd50 /
            // +0xd58) and are composed into the stock merge; X8U keeps its own backend, so nothing
            // is installed there — not even the native hooks (native_entry.cpp checks too).
            if (x9u) {
                Log.guard("MasterLutSlots", "master LUT slots", () -> MasterLutSlots.installCamera(classLoader));
                Log.guard("MasterContrast", "master contrast", () -> MasterContrast.installCamera(classLoader));
            }
            Log.guard("AiComposition", "ai composition", () -> AiComposition.installCamera(classLoader));
            Log.guard("CompositionEntryColumn", "composition entry column", () -> CompositionEntryColumn.installCamera(classLoader));
            Log.guard("PortraitZoom", "portrait 1x", () -> local.jiege.hook.portrait.PortraitZoom.installCamera(classLoader));
            Log.guard("QuickRuler", "quick ruler", () -> QuickRuler.installCamera(classLoader));
        }
    }
}
