#!/system/bin/sh

MODDIR=${0%/*}
. "$MODDIR/pkj_gen.sh"
. "$MODDIR/metamodule.sh"
metamodule_init "$MODDIR" /data/adb/omnicam_opus /dev/null

# Same as post-mount.sh, in case Hybrid Mount / OverlayFS registered an /odm
# mount after that stage. Only exact mountinfo entries are removed from KSU's
# per-app automatic-unmount list; this is not an umount.
metamodule_remove_odm_umounts

# customize.sh writes this marker when the zip was flashed over an existing module (an update);
# it tells uninstall.sh to keep the settings app. Clear it once this module's service phase has
# run, so a later uninstall.sh run is a genuine removal. Keep it while a staged update is still
# pending (the boot-time swap has not consumed it yet).
if [ ! -d /data/adb/modules_update/ricoh_pop_x9u ]; then
    rm -f /data/adb/.omnicam_opus_update 2>/dev/null
fi

# Device profile, same probe as post-fs-data.sh / post-mount.sh. Everything below that stages
# X9U stock files (25MP unlock tuning copies, the 200MP decision copy) is skipped on PKJ110:
# those files are derived from PMA110's lighthouse* tuning and X9U's decision tree.
detect_profile() {
    for P in ro.product.vendor.model ro.product.vendor.name \
             ro.product.model ro.product.name \
             ro.product.odm.model ro.product.odm.name \
             ro.product.bootimage.model \
             ro.build.product \
             ro.build.display.id \
             ro.oplus.version.my_manifest \
             ro.product.vendor.device ro.product.device ro.product.odm.device \
             ro.product.odm.vendor.device ro.vendor.oplus.device; do
        V=$(getprop "$P" 2>/dev/null)
        case "$V" in
            *PKJ110*) echo PKJ110; return ;;
            *PMA110*) echo PMA110; return ;;
        esac
    done
    if [ -f /odm/lib64/camera/com.qti.tuned.lighthousemain.bin ]; then
        echo PMA110
    else
        echo PKJ110
    fi
}
PROFILE=$(detect_profile)
PKJ_GEN=
if [ "$PROFILE" = PKJ110 ]; then
    PKJ_GEN=$(pkj_generation)
fi
PKJ_PAYLOAD="$MODDIR/payload_pkj110"
if [ "$PKJ_GEN" = "17.0.2.300" ]; then
    PKJ_PAYLOAD="$MODDIR/payload_pkj110_300"
fi

PREF_DIR=/data/user/0/com.oplus.camera/shared_prefs
PREF_FILE="$PREF_DIR/override_config_data.xml"
APP=/data/user/0/com.oplus.camera
OUT=$APP/files/ricoh_gr/lmt
GR_AVAILABLE='0.6(14),1(23),2(47),3(70),6(139),10(230)'
GR_MARKED='1.2173913(28),1.7391304(40)'

until [ -d "$APP" ]; do
    sleep 1
done

APP_UID=$(stat -c %u "$APP")
mkdir -p "$PREF_DIR"
chown "$APP_UID:$APP_UID" "$PREF_DIR"
chmod 0770 "$PREF_DIR"

if [ ! -f "$PREF_FILE" ]; then
    printf '%s\n' '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>' '<map>' '</map>' > "$PREF_FILE"
fi

set_config() {
    KEY=$1
    VALUE=$2
    if grep -q "name=\"$KEY\"" "$PREF_FILE"; then
        sed -i "s#<string name=\"$KEY\">[^<]*</string>#<string name=\"$KEY\">$VALUE</string>#" "$PREF_FILE"
    else
        sed -i "/<\/map>/i\    <string name=\"$KEY\">$VALUE</string>" "$PREF_FILE"
    fi
}

    set_config com.oplus.gr.mode.support 1
    set_config com.oplus.camera.mode.data.db.version 102
set_config com.oplus.available.gr.mode.zoomvalues "$GR_AVAILABLE"
set_config com.oplus.gr.mode.marked.zoomvalues "$GR_MARKED"
set_config com.oplus.camera.capture.hdr.cap.mode.value 'common,portrait,professional,night,highPixel,xpan,underWater,telephoto,gr,retroCamera'
set_config com.oplus.camera.preview.hdr.cap.mode.value 'common,professional,night,highPixel,xpan,underWater,telephoto,gr'

chown "$APP_UID:$APP_UID" "$PREF_FILE"
chmod 0660 "$PREF_FILE"
restorecon "$PREF_FILE"

mkdir -p "$OUT"
chown "$APP_UID:$APP_UID" "$APP/files"
chmod 0770 "$APP/files"
for ORIGINAL in /odm/etc/camera/basictone/lmt/*; do
    NAME=${ORIGINAL##*/}
    case "$NAME" in
        LMTPhotoLut*|SCLut*)
            # Palette LUTs stay in the shared ODM tree; GR uses its own profile.
            continue
            ;;
        SC16*|SC32*|CWCM*)
            # Keep the 36 original GR tables. A later attempt rebuilt 32 of them from vendor axis
            # curves; that reduced a 3D colour transform to three 1D curves and dyed neutral grey
            # green. The original tables keep R=G=B on every neutral input, so they are the only
            # safe capture baseline. User saturation is applied later; hue transport is handled by
            # GrToneParams and is isolated with persist.omnicam.grkeys=0.
            cp "$MODDIR/payload/gr_adjustment_lmt/$NAME" "$OUT/$NAME"
            ;;
        *)
            if [ -L "$OUT/$NAME" ]; then rm "$OUT/$NAME"; fi
            if [ -d "$ORIGINAL" ]; then
                mkdir -p "$OUT/$NAME"
                cp -R "$ORIGINAL/." "$OUT/$NAME/"
            else
                cp "$ORIGINAL" "$OUT/$NAME"
            fi
            ;;
    esac
done
# The X10 palette backend (persist.omnicam.palettebt=1) opens LMTPhotoLut0..3 in whatever LMT
# tree the frame hands over -- the GR tree included -- while GR bakes its tables as LMTLutN
# only. Publish the four names as plain copies of the GR tree's own tables so readLMTLut
# never lands on a null path (SIGSEGV on the GR still thread) or silently falls back to the
# host tree's ungraded tables.
if [ "$PKJ_GEN" = "17.0.2.300" ]; then
    rm -f "$OUT"/LMTPhotoLut* 2>/dev/null
else
    for i in 0 1 2 3; do
        if [ -f "$OUT/LMTLut$i" ] && [ ! -e "$OUT/LMTPhotoLut$i" ]; then
            cp "$OUT/LMTLut$i" "$OUT/LMTPhotoLut$i"
        fi
    done
fi
chown -R "$APP_UID:$APP_UID" "$APP/files/ricoh_gr"
restorecon -R "$APP/files/ricoh_gr"

# Master colour (大师色彩): engine data, scene front stage profiles, look tables (Lumix / film) and the M9 AWB block. Baked tables
# (files/jiege/mastercolor/live) come from the camera; they are dropped when the module changes so they
# are rebuilt from the new data. The selected look (written by the hook) survives the refresh.
MASTER_COLOR=$APP/files/jiege/mastercolor
MASTER_COLOR_STAMP=$(grep '^versionCode=' "$MODDIR/module.prop")
if [ "$(cat "$MASTER_COLOR/stamp" 2>/dev/null)" != "$MASTER_COLOR_STAMP" ] || ! cmp -s "$MODDIR/payload/master_color/hncs_engine.bin" "$MASTER_COLOR/hncs_engine.bin" || ! cmp -s "$MODDIR/payload/master_color/scene.bin" "$MASTER_COLOR/scene.bin" || ! cmp -s "$MODDIR/payload/master_color/fotufilm.bin" "$MASTER_COLOR/fotufilm.bin" || ! cmp -s "$MODDIR/payload/master_color/m9_awb_p3.bin" "$MASTER_COLOR/m9_awb_p3.bin" || ! cmp -s "$MODDIR/payload/master_color/m240_awb.bin" "$MASTER_COLOR/m240_awb.bin" || ! cmp -s "$MODDIR/payload/master_color/m10r_awb.bin" "$MASTER_COLOR/m10r_awb.bin" || ! diff -rq "$MODDIR/payload/master_color/looks" "$MASTER_COLOR/looks" >/dev/null 2>&1; then
    LOOK=$(cat "$MASTER_COLOR/look" 2>/dev/null)
    rm -rf "$MASTER_COLOR"
    mkdir -p "$MASTER_COLOR"
    cp "$MODDIR/payload/master_color/hncs_engine.bin" "$MASTER_COLOR/hncs_engine.bin"
    cp "$MODDIR/payload/master_color/scene.bin" "$MASTER_COLOR/scene.bin"
    cp "$MODDIR/payload/master_color/fotufilm.bin" "$MASTER_COLOR/fotufilm.bin"
    cp "$MODDIR/payload/master_color/m9_awb_p3.bin" "$MASTER_COLOR/m9_awb_p3.bin"
    cp "$MODDIR/payload/master_color/m240_awb.bin" "$MASTER_COLOR/m240_awb.bin"
    cp "$MODDIR/payload/master_color/m10r_awb.bin" "$MASTER_COLOR/m10r_awb.bin"
    cp -r "$MODDIR/payload/master_color/looks" "$MASTER_COLOR/looks"
    # Stamp only when everything landed: a half-staged directory that carries the stamp would never be retried
    # and master colour would bake nothing until the module is flashed again.
    STAGED_OK=1
    head -c 8 "$MASTER_COLOR/hncs_engine.bin" 2>/dev/null | grep -q HNCSENG1 || STAGED_OK=0
    for F in hncs_engine.bin scene.bin fotufilm.bin m9_awb_p3.bin m240_awb.bin m10r_awb.bin; do
        [ -s "$MASTER_COLOR/$F" ] || STAGED_OK=0
    done
    [ -d "$MASTER_COLOR/looks" ] || STAGED_OK=0
    if [ "$STAGED_OK" = 1 ]; then
        echo "$MASTER_COLOR_STAMP" > "$MASTER_COLOR/stamp"
        [ -n "$LOOK" ] && echo "$LOOK" > "$MASTER_COLOR/look"
    else
        rm -f "$MASTER_COLOR/stamp"
        echo "[service] master colour staging incomplete; retrying next boot"
    fi
fi
mkdir -p "$MASTER_COLOR/live"
# MonoPan50: the M3 vignette table for the camera, and the grain helper (monopan_helper.cpp), a process of its own that runs
# the original Monopan library from the payload; the camera hands it jobs through MONOPAN/job.
MONOPAN=$APP/files/jiege/monopan
mkdir -p "$MONOPAN/job"
cmp -s "$MODDIR/payload/monopan/leica_filter_param_m3.bin" "$MONOPAN/leica_filter_param_m3.bin" || cp "$MODDIR/payload/monopan/leica_filter_param_m3.bin" "$MONOPAN/leica_filter_param_m3.bin"
chown -R "$APP_UID:$APP_UID" "$MONOPAN"
chmod 0771 "$MONOPAN"
chmod 0770 "$MONOPAN/job"
restorecon -R "$MONOPAN"
# The vendor library loads the vendor OpenCL by name; the linker allows that only to programs outside /data/adb, so the helper
# and the library run from a copy in /data/local/tmp.
MPHELP=/data/local/tmp/monopan
mkdir -p "$MPHELP"
for F in monopan_helper libmialgo_monopan.so libmpancxx_sh.so mialgo_monopan_cl.bin; do
    cmp -s "$MODDIR/payload/monopan/$F" "$MPHELP/$F" || cp "$MODDIR/payload/monopan/$F" "$MPHELP/$F"
done
chmod 0755 "$MPHELP/monopan_helper"
pkill -f monopan_helper 2>/dev/null
rm -f "$MONOPAN/job/req" "$MONOPAN/job/done"
LD_LIBRARY_PATH="$MPHELP" nohup "$MPHELP/monopan_helper" "$MPHELP" "$MONOPAN/job" > /dev/null 2>&1 &
# GR watermark fonts: the styles name their fonts by URL, which the camera cannot load. Fonts the
# gallery already downloaded for its watermark editor are copied where the GR hook finds them
# (FZLTZCHK is also in the camera's own files/video_watermark).
GALLERY_FONTS=/data/user/0/com.coloros.gallery3d/files/watermark_master/materia
mkdir -p "$APP/files/jiege/fonts"
for FONT in GilroySemiBold.otf FZLTZCHK.TTF; do
    [ -f "$GALLERY_FONTS/$FONT" ] && ! cmp -s "$GALLERY_FONTS/$FONT" "$APP/files/jiege/fonts/$FONT" && cp "$GALLERY_FONTS/$FONT" "$APP/files/jiege/fonts/$FONT"
done
chown -R "$APP_UID:$APP_UID" "$APP/files/jiege"
chmod 0771 "$APP/files/jiege" "$MASTER_COLOR" "$MASTER_COLOR/live" "$MONOPAN"
restorecon -R "$APP/files/jiege"

# Stage POP before the gallery wait so camera resources are ready at startup.
ASSET_DIR="$APP/files/pop_port"
PLD_APP="$APP/files/odm/etc/camera/pld_watermark"
set_config com.oplus.feature.retro.camera.support 1
# Flash brightness slider (柔和/反差); the camera drives it through com.oplus.flash.IntensityControl.
set_config com.oplus.flashlevel.configurable.support 1
# Tilt-shift (移轴): HIDDEN since 3.2.02. Its capture cannot produce a usable still on this firmware:
# with the capture list as the app builds it the frame comes back in false colour, and with hybridraw
# dropped (the 8-bit route the tilt node needs, docs/TILT-SHIFT.md 9.3) the colour is right but
# APSCaptureModeManager::endCapture aborts on "pipeline_cfg_invalid" and takes the camera process with
# it. The remaining lever is the capture trigger table inside libAlgoProcess.so, not a JSON file.
# So the flag goes back to the platform default and the mode table is rebuilt once without the row;
# users then never see a shutter that writes false colour. To bring the mode back on a future firmware:
# set both flags to 1, delete this marker and the mode table, and reboot.
set_config com.oplus.feature.tilt.shift.photo.support 0
set_config com.oplus.feature.tilt.shift.fastvideo.support 0
TILT_HIDE_MARK="$MODDIR/tilt_hidden_3_2_02"
TILT_DB="$APP/databases/mode_data.db"
if [ ! -f "$TILT_HIDE_MARK" ] && [ -f "$TILT_DB" ] && grep -aq tiltShift "$TILT_DB"; then
    am force-stop com.oplus.camera
    rm -f "$TILT_DB" "$TILT_DB-journal" "$TILT_DB-wal" "$TILT_DB-shm"
fi
touch "$TILT_HIDE_MARK"
# [PKJ110] 3.2.02: the tilt node is no longer requested. TiltShiftCapture clears the request's tilt
# fields before APS sees them and keeps aps_algo_tilt_shift out of the capture list; the band is drawn
# on the saved still instead (TiltShiftSave). Both halves of the old arrangement were broken on this
# build: with the node in the list and hybridraw present the frame came back in false colour, and with
# hybridraw dropped the capture pipeline is empty -- APSCaptureModeManager::endCapture then aborts and
# takes the camera process down, which is what "拍移轴就闪退" was.
# So the old default must be migrated: hybridraw has to stay in the list. Done once (marker), and only
# for the value this module used to write; anything else is a deliberate choice and is left alone.
TILT_FIX_MARK="$MODDIR/tilt_fix_migrated"
if [ "$PROFILE" = PKJ110 ] && [ ! -f "$TILT_FIX_MARK" ]; then
    if [ "$(getprop persist.omnicam.tiltfix 2>/dev/null)" = "mfnr" ]; then
        setprop persist.omnicam.tiltfix "off"
    fi
    : > "$TILT_FIX_MARK"
fi
# [PKJ110] POP and 理光 GR are answered on by the config above, but the mode table is only built
# once. Clearing the camera data or losing a boot-time race can rebuild it from an incomplete
# feature view: measured here, mode_info held 19 rows with no retroCamera and no gr. Do not gate
# this repair with a one-shot marker. The marker survived a later 19-row rebuild and then blocked
# every subsequent repair, so the rows never came back. The config above is written on every boot;
# whenever the existing table is missing either mode, drop it so the camera rebuilds all 21 rows
# (retroCamera id 42 and gr id 39 included) from the current flags.
if [ "$PROFILE" = PKJ110 ] && [ -f "$TILT_DB" ]; then
    MODE_DB_OK=0
    if grep -aq retroCamera "$TILT_DB" \
        && toybox strings "$TILT_DB" 2>/dev/null | grep -Eq '^gr([^a-zA-Z]|$)'; then
        MODE_DB_OK=1
    fi
    if [ "$MODE_DB_OK" = 0 ]; then
        am force-stop com.oplus.camera
        rm -f "$TILT_DB" "$TILT_DB-journal" "$TILT_DB-wal" "$TILT_DB-shm"
    fi
fi
rm -f "$MODDIR/mode_db_reset_retro_gr"
chown "$APP_UID:$APP_UID" "$PREF_FILE"
chmod 0660 "$PREF_FILE"
restorecon "$PREF_FILE" 2>/dev/null || true
mkdir -p "$ASSET_DIR/setting_Retro" "$ASSET_DIR/meishe_lut" "$ASSET_DIR/pld_watermark" "$ASSET_DIR/apk_resources/json" "$ASSET_DIR/apk_resources/img" "$PLD_APP"
cp -f "$MODDIR/payload/setting_Retro/"* "$ASSET_DIR/setting_Retro/"
cp -f "$MODDIR/payload/meishe_lut/"* "$ASSET_DIR/meishe_lut/"
cp -a "$MODDIR/payload/pld_watermark/." "$ASSET_DIR/pld_watermark/"
cp -a "$MODDIR/payload/pld_watermark/." "$PLD_APP/"
cp -a "$MODDIR/payload/apk_resources/." "$ASSET_DIR/apk_resources/"
# [PKJ110] POP capture decision tree: X8U's stock /odm copy is an encrypted container, so the engine
# never sees the POP BasicTone branches and the sliders would not reach the saved photo.
# pop_path_remap.cpp serves this plaintext copy (X8U's own decoded text plus the POP branches,
# generated by OmniCam Muse's tools/patch_x8u_pop_decision.py) in place of the stock path.
# On the X9 Ultra the plaintext config is bind-mounted over /odm instead, so nothing is staged.
if [ "$PROFILE" = PKJ110 ]; then
    cp -f "$PKJ_PAYLOAD/pop_decision.json" \
        "$ASSET_DIR/oplus_camera_preview_decision_config.json"
else
    rm -f "$ASSET_DIR/oplus_camera_preview_decision_config.json"
fi
chown -R "$APP_UID:$APP_UID" "$APP/files/pop_port" "$APP/files/odm"
find "$ASSET_DIR" "$PLD_APP" -type d -exec chmod 0755 {} \;
find "$ASSET_DIR" "$PLD_APP" -type f -exec chmod 0644 {} \;
restorecon -R "$ASSET_DIR" "$APP/files/odm" 2>/dev/null || true

# Normal-mode 25MP unlock (tools/patch_25mp.py): the relaxed config copies; the settings hook adds the
# "enabled" marker while the switch is on and unlock25mp.cpp redirects reads to these copies.
#
# [PMA110] six files: the relaxed lighthouse* tuning, the APS table and the decision tree.
# [PKJ110] decision tree only. X9U's lighthouse*/APS copies describe sensor modes this camera does
#          not have (they would kill every shutter), while X8U's own unlock is exactly the decision
#          change: two HYBRIDRAW_2EXP_FULL_QBC plans lose their ISO / thermal / motion / burst
#          vetoes (Muse's tools/patch_x8u_unlock25mp.py). unlock25mp.cpp serves by name and falls
#          back to stock for anything missing, so only staging the decision file is enough.
UNLOCK_DIR="$APP/files/jiege/unlock25mp"
mkdir -p "$UNLOCK_DIR"
rm -f "$UNLOCK_DIR"/live50*  # staged by 1.3.0-1.3.5 (live 50MP, removed)
if [ "$PROFILE" = PMA110 ]; then
    cp -f "$MODDIR/payload/unlock25mp/"* "$UNLOCK_DIR/"
else
    rm -f "$UNLOCK_DIR"/lighthouse* "$UNLOCK_DIR"/oplus_camera_aps_config \
          "$UNLOCK_DIR"/oplus_camera_preview_decision_config.json
    cp -f "$PKJ_PAYLOAD/unlock25mp/oplus_camera_preview_decision_config.json" \
        "$UNLOCK_DIR/" 2>/dev/null || true
fi
chown -R "$APP_UID:$APP_UID" "$UNLOCK_DIR"
chmod 0771 "$UNLOCK_DIR"
find "$UNLOCK_DIR" -type f -exec chmod 0644 {} \;
restorecon -R "$UNLOCK_DIR" 2>/dev/null || true

# 哈苏超清 200MP without the big-face gate (tools/patch_200m_face.py): the decision copies; the settings
# hook adds the "enabled" marker while the switch is on and face200m.cpp redirects the decision read.
# [PMA110] only: 200MP readout does not exist on PKJ110.
FACE_DIR="$APP/files/jiege/face200m"
if [ "$PROFILE" = PMA110 ]; then
    mkdir -p "$FACE_DIR"
    cp -a "$MODDIR/payload/face200m/." "$FACE_DIR/"
    chown -R "$APP_UID:$APP_UID" "$FACE_DIR"
    find "$FACE_DIR" -type d -exec chmod 0771 {} \;
    find "$FACE_DIR" -type f -exec chmod 0644 {} \;
    restorecon -R "$FACE_DIR" 2>/dev/null || true
else
    rm -rf "$FACE_DIR"
fi

# The profile for the native half (unlock25mp / face200m / master colour read it before deciding
# whether to serve the staged copies).
PROFILE_FILE="$APP/files/jiege/profile"
mkdir -p "$APP/files/jiege"
printf '%s\n' "$PROFILE" > "$PROFILE_FILE"
chown "$APP_UID:$APP_UID" "$PROFILE_FILE" 2>/dev/null || true
chmod 0644 "$PROFILE_FILE"
restorecon "$PROFILE_FILE" 2>/dev/null || true

GALLERY=/data/user/0/com.coloros.gallery3d
until [ -d "$GALLERY" ]; do
    sleep 1
done
GALLERY_UID=$(stat -c %u "$GALLERY")
GALLERY_PREF="$GALLERY/shared_prefs/business_featureSwitch_config.xml"
WAIT=0
while [ ! -f "$GALLERY_PREF" ] && [ "$WAIT" -lt 120 ]; do
    sleep 1
    WAIT=$((WAIT + 1))
done
if [ -f "$GALLERY_PREF" ]; then
    if grep -q 'name="business_featureSwitch_is_camera_gr_supported"' "$GALLERY_PREF"; then
        sed -i 's/name="business_featureSwitch_is_camera_gr_supported" value="false"/name="business_featureSwitch_is_camera_gr_supported" value="true"/' "$GALLERY_PREF"
    else
        sed -i '/<\/map>/i\    <boolean name="business_featureSwitch_is_camera_gr_supported" value="true" />' "$GALLERY_PREF"
    fi
    chown "$GALLERY_UID:$GALLERY_UID" "$GALLERY_PREF"
    chmod 0660 "$GALLERY_PREF"
    restorecon "$GALLERY_PREF"
fi
STYLE_OUT="$GALLERY/files/ricoh_gr_styles"
mkdir -p "$STYLE_OUT"
# Camera unit SDK with the palette classes (CombineLut, PaletteColorTable) for the gallery's palette
# editor: GalleryColorPalette.replaceSdkLoader() loads this copy in place of the system jar. The path
# and the attributes mirror OmniCam Muse, where filter switching and palette drags coexist in one
# editing session - on the stock jar this line is where the editor went garbage and then black.
IPU_OUT="$GALLERY/files/jiege_ipu"
if [ "$PKJ_GEN" = "17.0.2.300" ]; then
    # 300 相册已自带官方调色盘，禁止旧 X10 SDK 在数据目录里残留后被加载。
    rm -rf "$IPU_OUT"
else
    mkdir -p "$IPU_OUT"
    cmp -s "$MODDIR/payload/ipu/com.oplus.camera.unit.sdk.jar" "$IPU_OUT/com.oplus.camera.unit.sdk.jar" \
        || cp -f "$MODDIR/payload/ipu/com.oplus.camera.unit.sdk.jar" "$IPU_OUT/"
    chown "$GALLERY_UID:$GALLERY_UID" "$IPU_OUT"
    chmod 0711 "$IPU_OUT"
    # The dex has to be read-only, and a root-owned file gets no MLS categories from restorecon alone:
    # take the directory's.
    chown 0:0 "$IPU_OUT/com.oplus.camera.unit.sdk.jar"
    chmod 0444 "$IPU_OUT/com.oplus.camera.unit.sdk.jar"
    restorecon "$IPU_OUT"
    chcon "$(ls -dZ "$IPU_OUT" | awk '{print $1}')" "$IPU_OUT/com.oplus.camera.unit.sdk.jar"
fi
cp "$MODDIR/payload/watermark_master_styles/"*.json "$STYLE_OUT/"
if [ -d "$MODDIR/payload/watermark_drawables" ]; then
    cp "$MODDIR/payload/watermark_drawables/"*.webp "$STYLE_OUT/" 2>/dev/null || true
fi
CAM_ML="$APP/files/mode_limit_watermark"
mkdir -p "$CAM_ML"
for i in 1 2 3 4 5; do
    ID="gr_style_${i}"
    NAME="gr_style_${i}.json"
    JSON="$MODDIR/payload/watermark_master_styles/$NAME"
    if [ -f "$JSON" ]; then
        mkdir -p "$CAM_ML/$ID"
        cp -f "$JSON" "$CAM_ML/$ID/$NAME"
        cp -f "$JSON" "$CAM_ML/$NAME"
        if [ -d "$MODDIR/payload/watermark_drawables" ]; then
            cp -f "$MODDIR/payload/watermark_drawables/"*.webp "$CAM_ML/$ID/" 2>/dev/null || true
        fi
    fi
done
if [ -d "$MODDIR/payload/watermark_drawables" ]; then
    cp -f "$MODDIR/payload/watermark_drawables/"*.webp "$CAM_ML/" 2>/dev/null || true
fi
chown -R "$GALLERY_UID:$GALLERY_UID" "$STYLE_OUT"
chmod 0644 "$STYLE_OUT"/*
restorecon -R "$STYLE_OUT"
MORE_OUT="$GALLERY/files/watermark_master/more_series"
mkdir -p "$MORE_OUT"
cp -f "$MODDIR/payload/more_series/"* "$MORE_OUT/"
for f in "$MORE_OUT"/background_*.jpg; do case "$f" in *_p3.jpg) ;; *) cp -f "$f" "${f%.jpg}_p3.jpg";; esac; done
chown -R "$GALLERY_UID:$GALLERY_UID" "$MORE_OUT"
chmod 0755 "$MORE_OUT"
chmod 0644 "$MORE_OUT"/*
restorecon -R "$MORE_OUT"
CAM_MORE="$APP/files/jiege/more_series"
mkdir -p "$CAM_MORE"
cp -f "$MODDIR/payload/more_series/"background_*.jpg "$MODDIR/payload/more_series/board_inner.png" "$CAM_MORE/"
chown -R "$APP_UID:$APP_UID" "$APP/files/jiege"
chmod 0755 "$CAM_MORE"
chmod 0644 "$CAM_MORE"/*
restorecon -R "$CAM_MORE"
for PHOCUS_OUT in "$GALLERY/files/watermark_master/phocus:$GALLERY_UID" "$APP/files/jiege/phocus:$APP_UID"; do
    DIR="${PHOCUS_OUT%:*}"
    OWNER="${PHOCUS_OUT##*:}"
    if [ -d "$MODDIR/payload/phocus_watermark" ]; then
        mkdir -p "$DIR/fonts" "$DIR/overlays"
        cp -f "$MODDIR/payload/phocus_watermark/fonts/"* "$DIR/fonts/"
        cp -f "$MODDIR/payload/phocus_watermark/overlays/"* "$DIR/overlays/"
        chown -R "$OWNER:$OWNER" "$DIR"
        find "$DIR" -type d -exec chmod 0755 {} \;
        find "$DIR" -type f -exec chmod 0644 {} \;
        restorecon -R "$DIR"
    fi
done
LEICA_OUT="$GALLERY/files/watermark_master/leica_series"
mkdir -p "$LEICA_OUT"
cp -f "$MODDIR/payload/leica_series/"* "$LEICA_OUT/"
for CACHED_LEICA in "$GALLERY/files/watermark_master/personalize_leica_"*.json; do
    [ -f "$CACHED_LEICA" ] || continue
    if ! grep -q '"paint"' "$CACHED_LEICA" 2>/dev/null; then
        rm -f "$CACHED_LEICA"
    fi
done
chown -R "$GALLERY_UID:$GALLERY_UID" "$LEICA_OUT"
chmod 0755 "$LEICA_OUT"
chmod 0644 "$LEICA_OUT"/*
restorecon -R "$LEICA_OUT"
for LEICA_ASSET_OUT in "$GALLERY/files/watermark_master/leica:$GALLERY_UID" "$APP/files/jiege/leica:$APP_UID"; do
    DIR="${LEICA_ASSET_OUT%:*}"
    OWNER="${LEICA_ASSET_OUT##*:}"
    if [ -d "$MODDIR/payload/leica_watermark" ]; then
        mkdir -p "$DIR"
        cp -a "$MODDIR/payload/leica_watermark/." "$DIR/"
        chown -R "$OWNER:$OWNER" "$DIR"
        find "$DIR" -type d -exec chmod 0755 {} \;
        find "$DIR" -type f -exec chmod 0644 {} \;
        restorecon -R "$DIR"
    fi
done
LOGO_OUT="$GALLERY/files/earth_explorer"
mkdir -p "$LOGO_OUT"
cp -f "$MODDIR/payload/earth_explorer/"*.png "$LOGO_OUT/"
chown -R "$GALLERY_UID:$GALLERY_UID" "$LOGO_OUT"
chmod 0755 "$LOGO_OUT"
chmod 0644 "$LOGO_OUT"/*
restorecon -R "$LOGO_OUT"
chown -R "$APP_UID:$APP_UID" "$CAM_ML"
find "$CAM_ML" -type f -exec chmod 0644 {} \;
find "$CAM_ML" -type d -exec chmod 0755 {} \;
restorecon -R "$CAM_ML"
