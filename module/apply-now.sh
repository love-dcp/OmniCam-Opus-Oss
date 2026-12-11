#!/system/bin/sh
# apply-now.sh -- replay the boot-time bindings in place, no reboot of any kind needed.
#
# Why this exists: post-fs-data.sh only runs at boot. Flashing an updated module replaces
# /data/adb/modules/<id> wholesale, and every bind whose source lives inside the module directory
# then keeps serving the deleted inode. On PKJ110 that is four targets:
#
#   payload_pkj110/camera_unit_config              -> /odm/etc/camera/config/
#   payload_pkj110/camera_unit_feature_config.protobuf
#   payload_pkj110/oplus_camera_algo_switch_config
#   payload_pkj110_201/lib64/com.qti.stats.caflogicaldriver.so
#                                                  -> /vendor/lib64/camera/components/
#
# A soft reboot (`setprop ctl.restart zygote`) restarts userspace only: it does NOT re-run init's
# post-fs-data trigger, so it leaves those binds on the old inode too. That is the gap Muse's
# tools/after_reboot_201.sh filled with "replaying native mounts"; this is the same step, without
# the zygote restart, which this module does not need (see below).
#
# The hook code is not involved: LSPosed loads the module from the *installed* package
# (/data/app/.../local.jiege.camera/base.apk), not from the copy under the module directory, so
# `adb install -r` plus a camera force-stop already picks up a new build.
#
# Usage (root):
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh           # stop camera, replay, verify
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh --check   # report only, change nothing
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh --keep-camera
#
# Safe to run repeatedly: post-fs-data.sh releases its own binds first and rebuilds the merged
# trees from the stock directories, so nothing is stacked twice.

MODDIR=${0%/*}
CHECK_ONLY=0
KEEP_CAMERA=0
for ARG in "$@"; do
    case "$ARG" in
        --check)       CHECK_ONLY=1 ;;
        --keep-camera) KEEP_CAMERA=1 ;;
        *) echo "unknown option: $ARG" >&2; exit 2 ;;
    esac
done

if [ "$(id -u)" != "0" ]; then
    echo "need root" >&2
    exit 1
fi
if [ ! -f "$MODDIR/post-fs-data.sh" ]; then
    echo "post-fs-data.sh not found next to this script ($MODDIR)" >&2
    exit 1
fi

# Same probe as post-fs-data.sh / post-mount.sh -- keep the three in step.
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
    elif [ -f /odm/lib64/camera/com.qti.tuned.zfmain.bin ]; then
        echo PKJ110
    else
        echo PKJ110
    fi
}

# The PKJ110 native payload is pinned to the camera stack it was built for (see post-fs-data.sh):
# 17.0.0.x and 17.0.1.201 carry different libextensionlayer.so and get different payload trees.
# Never guess by build string alone -- pick by the stock library's md5, exactly like boot does.
pkj_payload_dir() {
    CUR=$(md5sum /odm/lib64/libextensionlayer.so 2>/dev/null | cut -d' ' -f1)
    case "$CUR" in
        6af236b1dbfae3629c86e8f956d33f77) echo "$MODDIR/payload_pkj110" ;;
        36d10228409c766502b8e67566c6be49) echo "$MODDIR/payload_pkj110_201" ;;
        47db6163f275a0fe2430315d447a6390|6c3d0eb13f2e2dd0efa6e608b5d70b43)
            # One of ours is already bound; it came from the 17.0.1.201 tree.
            echo "$MODDIR/payload_pkj110_201" ;;
        *)
            # Unreadable / unknown: the configs below still come from payload_pkj110, and the
            # fingerprint check will say so instead of silently passing.
            echo "" ;;
    esac
}

PROFILE=$(detect_profile)
echo "profile=$PROFILE  module=$MODDIR"

# target<TAB>source, one per line. Written out instead of guessed from the file name: the config
# pair lives in payload_pkj110 while the native patches live in the per-build payload tree.
pairs() {
    if [ "$PROFILE" = PMA110 ]; then
        for NAME in camera_unit_config camera_unit_feature_config.protobuf oplus_camera_config \
                    oplus_camera_algo_switch_config oplus_camera_aps_config \
                    oplus_camera_preview_decision_config.json; do
            printf '%s\t%s\n' "/odm/etc/camera/config/$NAME" "$MODDIR/payload/$NAME"
        done
        printf '%s\t%s\n' /odm/etc/audio/audio_policy_volumes.xml "$MODDIR/payload/audio_policy_volumes.xml"
        for NAME in gamma_preview_sdr_conf.json gamma_quick_sdr_conf.json gamma_preview_hdr_conf.json; do
            printf '%s\t%s\n' "/odm/etc/camera/$NAME" "$MODDIR/payload/gamma/$NAME"
        done
        for LENS in main wide tele; do
            printf '%s\t%s\n' "/odm/lib64/camera/com.qti.tuned.lighthouse${LENS}.bin" \
                "$MODDIR/payload/isp/com.qti.tuned.lighthouse${LENS}.bin"
        done
    else
        for NAME in camera_unit_config camera_unit_feature_config.protobuf \
                    oplus_camera_algo_switch_config; do
            printf '%s\t%s\n' "/odm/etc/camera/config/$NAME" "$MODDIR/payload_pkj110/$NAME"
        done
        PKJ=$(pkj_payload_dir)
        if [ -n "$PKJ" ] && [ -f "$PKJ/lib64/com.qti.stats.caflogicaldriver.so" ]; then
            printf '%s\t%s\n' \
                /vendor/lib64/camera/components/com.qti.stats.caflogicaldriver.so \
                "$PKJ/lib64/com.qti.stats.caflogicaldriver.so"
        fi
        if [ -n "$PKJ" ] && [ -f "$PKJ/etc/oplus_eis_camera.vcfg" ]; then
            printf '%s\t%s\n' /odm/etc/camera/oplus_eis_camera.vcfg "$PKJ/etc/oplus_eis_camera.vcfg"
        fi
        if [ -f "$MODDIR/payload/algo/libAlgoInterface_pkj110.so" ]; then
            printf '%s\t%s\n' /odm/lib64/libAlgoInterface.so \
                "$MODDIR/payload/algo/libAlgoInterface_pkj110.so"
        fi
        if [ -f "$MODDIR/enable_native_isz" ] && [ -n "$PKJ" ] \
            && [ -f "$PKJ/lib64/libextensionlayer.so" ]; then
            printf '%s\t%s\n' /odm/lib64/libextensionlayer.so "$PKJ/lib64/libextensionlayer.so"
        fi
    fi
}

# Where a target's bind comes from, or nothing when it is not bind-mounted at all. mountinfo
# field 4 is the path inside the mount's own filesystem, and /data is one f2fs mounted at its
# root, so a module file shows up as "/adb/modules/..." there and needs the /data back.
bind_source() {
    awk -v tgt="$1" '$5 == tgt { print $4; exit }' /proc/self/mountinfo 2>/dev/null \
        | sed 's#^/adb/#/data/adb/#'
}

report() {
    echo ""
    echo "== current binds =="
    pairs | while IFS='	' read -r T S; do
        B=$(bind_source "$T")
        case "$B" in
            */modules/*) V=module ;;
            "")          V=stock  ;;
            *)           V=other  ;;
        esac
        echo "$V   $T"
        echo "       <- ${B:-（未挂载，读原厂）}"
    done
    # The palette backend is not one of pairs(): its bind comes from post-mount.sh, so it has to
    # be reported (and later applied) on its own.
    if [ "$PROFILE" = PKJ110 ]; then
        B=$(bind_source /odm/lib64/libBasicTonePhoto.so)
        echo ""
        echo "palette backend: $(getprop persist.omnicam.palettebt 2>/dev/null | sed 's/^$/unset/')  $([ -n "$B" ] && echo bound || echo stock)"
        echo "       <- ${B:-（未挂载，读原厂）}"
    fi
}

if [ "$CHECK_ONLY" = "1" ]; then
    report
    echo ""
    echo "check-only: nothing changed"
    exit 0
fi

# The rebind has a window of a few milliseconds per target where the target resolves to the stock
# file underneath. Stopping the camera and the provider first keeps anything from reading there,
# and a stopped provider also lets the old bind be unmounted instead of stacked on top of.
# init starts the provider as "vendor.camera-provider"; the process it spawns is named
# vendor.qti.camera.provider-service_64, which is what pidof sees -- stop/start need the former.
PROVIDER_SVC=vendor.camera-provider
PROVIDER_PROC=vendor.qti.camera.provider-service_64
STOPPED=0
if [ "$KEEP_CAMERA" = "0" ]; then
    echo "== stopping camera =="
    am force-stop com.oplus.camera > /dev/null 2>&1 || true
    if [ "$(getprop init.svc.$PROVIDER_SVC 2>/dev/null)" = "running" ]; then
        stop "$PROVIDER_SVC" 2>/dev/null && STOPPED=1 && echo "  $PROVIDER_SVC stopped"
        N=0
        while [ -n "$(pidof "$PROVIDER_PROC" 2>/dev/null)" ] && [ "$N" -lt 30 ]; do
            sleep 0.1
            N=$((N + 1))
        done
    fi
fi

# Lazy-detach whatever is bound on our targets. Without this the old file bind answers EBUSY while
# any process still maps it, and post-fs-data.sh then stacks a second bind on top instead of
# replacing the first -- which is exactly the stale-inode case this script exists to clear.
pairs | while IFS='	' read -r T S; do
    [ -n "$(bind_source "$T")" ] && umount -l "$T" 2>/dev/null
done

echo ""
echo "== replaying post-fs-data.sh =="
APPLY_FAILED=0
if sh "$MODDIR/post-fs-data.sh"; then
    echo "  ok"
else
    echo "  FAILED (exit $?)" >&2
    APPLY_FAILED=1
fi
[ -f "$MODDIR/bind.log" ] && tail -8 "$MODDIR/bind.log"

# --- [PKJ110] palette backend ----------------------------------------------------------------
# post-mount.sh owns this bind at boot, and apply-now.sh replays post-fs-data.sh only, so an
# in-place update would otherwise leave the provider on whatever basic-tone library it already
# had mapped. Same source, same label, same order as post-mount.sh: the X10 backend carries
# BasicTonePaletteProcessNext, the stock X8U one does not.
PALETTE_SRC="$MODDIR/payload/lib64/libBasicTonePhotoX10.so"
PALETTE_TGT=/odm/lib64/libBasicTonePhoto.so
BAD=0
echo ""
echo "== palette backend (PKJ110) =="
if [ "$PROFILE" = PKJ110 ]; then
    if [ "$(getprop persist.omnicam.palettebt 2>/dev/null)" = "1" ]; then
        if [ ! -f "$PALETTE_SRC" ] || [ ! -f "$PALETTE_TGT" ]; then
            echo "  palette backend FAILED: source or target missing" >&2
            BAD=1
        else
            chown root:root "$PALETTE_SRC"
            chmod 0644 "$PALETTE_SRC"
            if chcon u:object_r:same_process_hal_file:s0 "$PALETTE_SRC" 2>/dev/null; then
                umount -l "$PALETTE_TGT" 2>/dev/null
                if mount --bind "$PALETTE_SRC" "$PALETTE_TGT"; then
                    echo "  X10 palette backend bound ($(md5sum "$PALETTE_TGT" | cut -d' ' -f1))"
                else
                    echo "  BIND FAILED on $PALETTE_TGT" >&2
                    BAD=1
                fi
            else
                echo "  palette backend FAILED: SELinux label" >&2
                BAD=1
            fi
        fi
    else
        umount -l "$PALETTE_TGT" 2>/dev/null
        echo "  stock basic-tone (palettebt=$(getprop persist.omnicam.palettebt 2>/dev/null), X10 payload $([ -f "$PALETTE_SRC" ] && echo present || echo missing))"
    fi
else
    echo "  not applicable (profile=$PROFILE)"
fi

report

# Fingerprint check: a live file that still differs from the payload means the bind did not take.
# This is the only line of defence against the silent case, where the camera keeps reading the
# deleted inode of a previous build.
echo ""
echo "== fingerprints =="
PAIR_LIST="$MODDIR/.apply-now-pairs"
pairs > "$PAIR_LIST"
while IFS='	' read -r T S; do
    LIVE=$(md5sum "$T" 2>/dev/null | cut -d' ' -f1)
    WANT=$(md5sum "$S" 2>/dev/null | cut -d' ' -f1)
    if [ -z "$WANT" ]; then
        echo "MISSING ${T##*/} (payload missing: $S)" >&2
        BAD=1
    elif [ "$LIVE" = "$WANT" ]; then
        echo "ok    ${T##*/}"
    else
        echo "STALE ${T##*/}  live=${LIVE:-none} payload=$WANT"
        BAD=1
    fi
done < "$PAIR_LIST"
rm -f "$PAIR_LIST"

if [ "$APPLY_FAILED" != "0" ] || [ "$BAD" != "0" ]; then
    echo "" >&2
    echo "apply-now: one or more payload binds are stale; keep the camera closed" >&2
    exit 1
fi

if [ "$STOPPED" = "1" ]; then
    if ! start "$PROVIDER_SVC" 2>/dev/null; then
        echo "apply-now: failed to restart $PROVIDER_SVC; keep the camera closed" >&2
        exit 1
    fi
    echo ""
    echo "  $PROVIDER_SVC started"
fi

echo ""
echo "done. open the camera when ready: monkey -p com.oplus.camera -c android.intent.category.LAUNCHER 1"
