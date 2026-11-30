#!/usr/bin/env bash
# Device snapshot for the OmniCam Opus module on PKJ110 (Find X8 Ultra).
#
#   bash tools/device_snapshot.sh take [label]     # capture, default label = timestamp
#   bash tools/device_snapshot.sh diff <A> [B]     # A/B are directories under work/snapshots
#   bash tools/device_snapshot.sh list
#
# Why: the module touches three kinds of state that are easy to confuse when something breaks
# after an update -- the bind table (/odm/etc/camera/*, /odm/lib64, /vendor/lib64/camera/
# components), the staged app data (camera + gallery sandboxes, merged resource trees under
# /data/adb/omnicam_opus) and persistent properties (persist.omnicam.*, persist.vendor.camera.*).
# A before/after diff of plain text is enough to tell "the flash lost my binds" apart from "the
# camera itself changed its mind".
#
# Everything is read-only on the device (md5sum / getprop / find); it writes only to
# /data/local/tmp/omnicam_snap_<label>, which is pulled and then left alone.
set -u

export MSYS_NO_PATHCONV=1
ADB=adb
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SNAP_ROOT="$ROOT_DIR/work/snapshots"
DEV_BASE=/data/local/tmp

say() { printf '%s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

need_device() {
    $ADB wait-for-device
    [ "$($ADB get-state 2>/dev/null | tr -d '\r')" = "device" ] || die "device not in 'device' state"
    $ADB shell "su -c id" 2>/dev/null | grep -q "uid=0" || die "no root (su -c id)"
}

# The collector runs on the phone under su. Kept in a heredoc so a snapshot is one file to read.
collector() {
    cat <<'DEV'
#!/system/bin/sh
# Runs on device under su. $1 = label. Read-only apart from its own output directory.
set -u
L="$1"
OUT=/data/local/tmp/omnicam_snap_$L
rm -rf "$OUT"; mkdir -p "$OUT/logs" || exit 1
MOD=/data/adb/modules/ricoh_pop_x9u

{
    echo "label=$L"
    echo "time=$(date '+%Y-%m-%d %H:%M:%S %z')"
    echo "model=$(getprop ro.product.vendor.model)"
    echo "build=$(getprop ro.build.display.id)"
    echo "android=$(getprop ro.build.version.release)"
    echo "kernel=$(uname -r)"
    echo "uptime_s=$(cut -d' ' -f1 /proc/uptime)"
    echo "boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)"
    echo "module_prop:"
    sed 's/^/  /' "$MOD/module.prop" 2>/dev/null
} > "$OUT/meta.txt"

# --- installed modules -------------------------------------------------------
: > "$OUT/modules.txt"
for D in /data/adb/modules/*/; do
    [ -d "$D" ] || continue
    {
        echo "== ${D%/}"
        sed 's/^/   /' "$D/module.prop" 2>/dev/null
        [ -f "$D/disable" ] && echo "   DISABLED"
        [ -f "$D/remove" ] && echo "   REMOVE_PENDING"
        echo "   files: $(find "$D" -type f 2>/dev/null | wc -l)"
    } >> "$OUT/modules.txt"
done
ls -1 /data/adb/modules_update 2>/dev/null > "$OUT/modules_update.txt"

# --- our module tree ---------------------------------------------------------
find "$MOD" -type f -exec md5sum {} + 2>/dev/null | sort -k2 > "$OUT/module_files.md5"
ls -lZ "$MOD" 2>/dev/null > "$OUT/module_lsZ.txt"
for F in bind.log mount.log install.log; do
    [ -f "$MOD/$F" ] && cp -a "$MOD/$F" "$OUT/logs/$F"
done
# The scripts themselves, not just their hashes: a behaviour change is usually in the text.
mkdir -p "$OUT/scripts"
for F in "$MOD"/*.sh "$MOD"/module.prop; do
    [ -f "$F" ] && cp -a "$F" "$OUT/scripts/"
done
for F in enable_native_isz disable_caf_ubsan_fix disable_eis_config \
         disable_pro_video_isz disable_opengate force_pkj_payload; do
    [ -f "$MOD/$F" ] && echo "$F present" >> "$OUT/module_flags.txt"
done

# --- bind table --------------------------------------------------------------
# mountinfo field 4 = source path inside its own filesystem, field 5 = mount point.
# /data is a single f2fs mounted at its root, so module sources read as /adb/modules/...
awk '{print $4" -> "$5}' /proc/self/mountinfo \
    | grep -E '/adb/(modules|omnicam)| /odm/etc/camera| /odm/lib64| /vendor/lib64/camera| /odm/etc/audio' \
    | sed 's#^/adb/#/data/adb/#' | sort > "$OUT/binds.txt"
# Stacking shows up as several lines with the same target; that is a bug we have hit before.
awk -F' -> ' '{print $2}' "$OUT/binds.txt" | sort | uniq -c | sort -rn | awk '$1>1' > "$OUT/binds_stacked.txt"

# --- properties --------------------------------------------------------------
getprop | grep -E '\[(persist\.omnicam|persist\.vendor\.camera|persist\.camera|vendor\.debug\.camera)' \
    | sort > "$OUT/props.txt"

# --- packages ----------------------------------------------------------------
: > "$OUT/packages.txt"
for P in com.oplus.camera com.coloros.gallery3d local.jiege.camera; do
    {
        echo "== $P"
        dumpsys package "$P" 2>/dev/null \
            | grep -E 'versionCode=|versionName=|firstInstallTime|lastUpdateTime|codePath' | head -5
    } >> "$OUT/packages.txt"
done

# --- what the camera actually reads right now --------------------------------
md5sum /odm/etc/camera/config/* 2>/dev/null | sort > "$OUT/odm_configs.md5"
md5sum /odm/lib64/libBasicTonePhoto.so /odm/lib64/libAlgoInterface.so \
       /odm/lib64/libmsnativefilter.so /odm/lib64/libextensionlayer.so \
       /vendor/lib64/camera/components/com.qti.stats.caflogicaldriver.so 2>/dev/null > "$OUT/odm_libs.md5"
ls -lZ /odm/etc/camera 2>/dev/null > "$OUT/odm_camera_lsZ.txt"

# --- merged resource trees ---------------------------------------------------
if [ -d /data/adb/omnicam_opus ]; then
    find /data/adb/omnicam_opus -maxdepth 2 2>/dev/null | sort > "$OUT/merged_tree.txt"
    find /data/adb/omnicam_opus -type f -exec md5sum {} + 2>/dev/null | sort -k2 > "$OUT/merged.md5"
fi

# --- staged app data ---------------------------------------------------------
CAM=/data/user/0/com.oplus.camera
GAL=/data/user/0/com.coloros.gallery3d
{
    echo "== camera files"; find "$CAM/files" -maxdepth 3 2>/dev/null | sort
    echo "== camera prefs"; ls -1 "$CAM/shared_prefs" 2>/dev/null | sort
    echo "== gallery files/watermark_master"; find "$GAL/files/watermark_master" -maxdepth 2 2>/dev/null | sort
    echo "== gallery files/other"
    for D in ricoh_gr_styles earth_explorer jiege_ipu; do
        echo "-- $D: $(ls -1 "$GAL/files/$D" 2>/dev/null | wc -l) entries"
    done
    echo "== gallery prefs"; ls -1 "$GAL/shared_prefs" 2>/dev/null | sort
} > "$OUT/app_data.txt"
if [ -f "$CAM/shared_prefs/override_config_data.xml" ]; then
    grep -o 'name="[^"]*"' "$CAM/shared_prefs/override_config_data.xml" | sort > "$OUT/override_keys.txt"
    # Keep the file itself: the keys alone do not say what the values were.
    cp -a "$CAM/shared_prefs/override_config_data.xml" "$OUT/logs/" 2>/dev/null
fi
if [ -f "$GAL/shared_prefs/business_featureSwitch_config.xml" ]; then
    grep -o 'name="[^"]*"' "$GAL/shared_prefs/business_featureSwitch_config.xml" | sort \
        > "$OUT/gallery_pref_keys.txt"
    cp -a "$GAL/shared_prefs/business_featureSwitch_config.xml" "$OUT/logs/" 2>/dev/null
fi

# --- LSPosed ---------------------------------------------------------------
ls -1 /data/adb/lspd/log 2>/dev/null | tail -20 > "$OUT/lsposed_logs.txt"
cp -a /data/adb/lspd/config/modules_config.db "$OUT/logs/" 2>/dev/null
P=$(pidof com.oplus.camera 2>/dev/null)
if [ -n "${P:-}" ]; then
    echo "camera pid=$P" > "$OUT/lsposed_inject.txt"
    echo "maps lsposed=$(grep -ic lsposed /proc/$P/maps)" >> "$OUT/lsposed_inject.txt"
    grep -o '/data/app/[^ ]*local\.jiege[^ ]*' /proc/$P/maps 2>/dev/null | sort -u \
        >> "$OUT/lsposed_inject.txt"
fi

# adb pull runs as the shell user: the LSPosed db is copied root-only, so relax the tree.
chmod -R a+rX "$OUT" 2>/dev/null

echo "$OUT"
DEV
}

cmd_take() {
    local label="${1:-$(date +%Y%m%d-%H%M%S)}"
    local dev_out="$DEV_BASE/omnicam_snap_$label"
    local local_out="$SNAP_ROOT/$label"
    need_device
    mkdir -p "$SNAP_ROOT"
    # adb here is a Windows binary: keep the staged copy inside the project, /tmp is not visible
    STAGE="$ROOT_DIR/work/.snap_collect.sh"
    mkdir -p "$ROOT_DIR/work"
    collector > "$STAGE"
    $ADB push "$(cygpath -w "$STAGE" 2>/dev/null || echo "$STAGE")" \
        "$DEV_BASE/omnicam_snap_collect.sh" > /dev/null || die "push failed"
    say "collecting ($label) ..."
    $ADB shell "su -c 'sh $DEV_BASE/omnicam_snap_collect.sh $label'" | tr -d '\r'
    rm -rf "$local_out" "$SNAP_ROOT/omnicam_snap_$label"
    $ADB pull "$dev_out" "$(cygpath -w "$SNAP_ROOT" 2>/dev/null || echo "$SNAP_ROOT")" > /dev/null 2>&1 \
        || die "pull failed"
    $ADB shell "su -c 'rm -rf $dev_out $DEV_BASE/omnicam_snap_collect.sh'" > /dev/null 2>&1
    # adb pull lands in <root>/omnicam_snap_<label>; keep the label-only directory name.
    if [ -d "$SNAP_ROOT/omnicam_snap_$label" ]; then
        mv "$SNAP_ROOT/omnicam_snap_$label" "$local_out"
    fi
    [ -d "$local_out" ] || die "no files pulled into $local_out"
    say "snapshot: $local_out"
    sizes=$(du -sh "$local_out" 2>/dev/null | cut -f1)
    say "  $(find "$local_out" -type f | wc -l) files, $sizes"
    say "  binds: $(grep -c . "$local_out/binds.txt" 2>/dev/null) | stacked targets: $(grep -c . "$local_out/binds_stacked.txt" 2>/dev/null)"
    say "  diff later: bash tools/device_snapshot.sh diff $label <newlabel>"
}

cmd_list() {
    [ -d "$SNAP_ROOT" ] || { say "no snapshots yet"; return 0; }
    for D in "$SNAP_ROOT"/*/; do
        [ -d "$D" ] || continue
        N=${D%/}; N=${N##*/}
        T=$(sed -n 's/^time=//p' "$D/meta.txt" 2>/dev/null)
        B=$(sed -n 's/^build=//p' "$D/meta.txt" 2>/dev/null)
        say "$(printf '%-28s %s  %s' "$N" "${T:-?}" "${B:-?}")"
    done
}

# Text files worth comparing; meta.txt is time/uptime only and logs/ churns by itself.
DIFF_FILES="binds.txt binds_stacked.txt modules.txt modules_update.txt module_files.md5 \
module_lsZ.txt module_flags.txt props.txt packages.txt odm_configs.md5 odm_libs.md5 \
merged_tree.txt merged.md5 app_data.txt override_keys.txt gallery_pref_keys.txt \
lsposed_inject.txt"

cmd_diff() {
    local a="$1" b="${2:-}" 
    [ -n "$a" ] || die "usage: diff <A> [B]"
    [ -d "$SNAP_ROOT/$a" ] || die "no snapshot $a"
    if [ -z "$b" ]; then
        b=$(ls -1 "$SNAP_ROOT" | sort | tail -1)
        [ "$b" = "$a" ] && die "only one snapshot; take another first"
    fi
    [ -d "$SNAP_ROOT/$b" ] || die "no snapshot $b"
    say "A=$a"
    say "B=$b"
    local f changed=0
    for f in $DIFF_FILES; do
        local fa="$SNAP_ROOT/$a/$f" fb="$SNAP_ROOT/$b/$f"
        [ -f "$fa" ] || [ -f "$fb" ] || continue
        if ! diff -q "$fa" "$fb" > /dev/null 2>&1; then
            changed=$((changed + 1))
            say ""
            say "----- $f -----"
            diff -u "$fa" "$fb" 2>/dev/null | sed -n '3,200p'
        fi
    done
    say ""
    if [ "$changed" = "0" ]; then
        say "identical: all $(echo $DIFF_FILES | wc -w) tracked files match"
    else
        say "$changed of $(echo $DIFF_FILES | wc -w) tracked files differ"
    fi
}

case "${1:-}" in
    take) shift; cmd_take "$@" ;;
    diff) shift; cmd_diff "$@" ;;
    list) cmd_list ;;
    *) say "usage: bash tools/device_snapshot.sh take [label] | diff <A> [B] | list"; exit 2 ;;
esac
