#!/system/bin/sh
#
# Library replacement, after the overlay mount and before zygote.
#
# KernelSU runs the stages in this order inside post-fs-data:
#     post-fs-data.sh -> load system.prop -> metamount.sh (mounts every module's system/ tree)
#         -> post-mount.sh
# so this runs after the overlay and can still key on the device.
#
#   PMA110 (Find X9 Ultra) - installs the module's X9U backends over /odm/lib64:
#                            libAlgoInterface.so (POP capture / palette nodes), libmsnativefilter.so
#                            (fisheye, soft focus, light flow), the BasicTone router and its two
#                            X9/X10 backends.
#   PKJ110 (Find X8 Ultra) - keeps X8U's stock algorithm libraries, and swaps only the BasicTone
#                            backend plus the grain-patched libAlgoInterface.so built for this exact
#                            engine (post-fs-data.sh binds it): X8U's libAlgoInterface.so /
#                            libmsnativefilter.so are different
#                            builds with different internal offsets, so the X9U patches cannot be
#                            bound there. X8U's stock libBasicTonePhoto.so carries no palette code
#                            at all -- the capture keeps iPaletteFlag = 0 and the 影调/饱和度 panel
#                            never reaches the JPEG -- so the X10 backend is bound by default
#                            (post-fs-data.sh seeds persist.omnicam.palettebt=1 on a fresh
#                            install). Measured trade-off on PKJ110: master-colour captures keep
#                            meanSat 0.6011 with the X10 backend against 0.0647 stock, i.e. the
#                            master look does not bake in. Set persist.omnicam.palettebt=0 and
#                            re-run apply-now.sh to go back to the stock backend.
set -eu
MODDIR=${0%/*}
LOG=$MODDIR/mount.log
: > "$LOG"
log() { echo "$1" >> "$LOG"; }

getprop_safe() {
    getprop "$1" 2>/dev/null
}

detect_profile() {
    # Keep this identical to post-fs-data.sh. The model name is NOT in ro.product.device on this
    # platform: PKJ110 reports OP5DD3L1 there, so a device-based probe silently falls through to
    # the ISP fallback. Verified on PKJ110: ro.product.model=PKJ110.
    for P in ro.product.vendor.model ro.product.vendor.name \
             ro.product.model ro.product.name \
             ro.product.odm.model ro.product.odm.name \
             ro.product.bootimage.model \
             ro.build.product \
             ro.build.display.id \
             ro.oplus.version.my_manifest \
             ro.product.vendor.device ro.product.device ro.product.odm.device \
             ro.product.odm.vendor.device ro.vendor.oplus.device; do
        V=$(getprop_safe "$P")
        case "$V" in
            *PKJ110*) log "detect: $P=$V"; echo PKJ110; return ;;
            *PMA110*) log "detect: $P=$V"; echo PMA110; return ;;
        esac
    done
    if [ -f /odm/lib64/camera/com.qti.tuned.lighthousemain.bin ]; then
        log "detect: lighthouse ISP tuning present"
        echo PMA110
    elif [ -f /odm/lib64/camera/com.qti.tuned.zfmain.bin ]; then
        log "detect: zf ISP tuning present"
        echo PKJ110
    else
        log "detect: unknown device, assuming PKJ110 (backends left stock)"
        echo PKJ110
    fi
}

bind_library() {
    NAME=$1
    SOURCE="${2:-$MODDIR/payload/lib64/$NAME}"
    TARGET="/odm/lib64/$NAME"
    if [ ! -f "$SOURCE" ]; then log "lib skip $NAME: no source"; return 0; fi
    if [ ! -f "$TARGET" ]; then log "lib skip $NAME: target absent"; return 0; fi
    chown root:root "$SOURCE"
    chmod 0644 "$SOURCE"
    chcon u:object_r:same_process_hal_file:s0 "$SOURCE" 2>>"$LOG" || true
    if mount --bind "$SOURCE" "$TARGET" >> "$LOG" 2>&1; then
        log "lib bind ok $TARGET ($(stat -c %s "$SOURCE") B)"
    else
        log "lib bind FAIL $TARGET"
    fi
}

detach_if_bound() {
    TARGET=$1
    if grep -q " $TARGET " /proc/self/mounts 2>/dev/null; then
        umount -l "$TARGET" 2>>"$LOG" && log "detached stale bind $TARGET" || true
    fi
}

# The two own BasicTone backends are plain payload files, bound one at a time. They used to live
# under system/odm/lib64/, which system-mounting installs overlay unconditionally -- on an X8U that
# put X9 backends next to the stock library whether this script wanted them or not. Keeping them in
# payload/lib64 lets the profile branch below decide.
PAYLOAD_LIB="$MODDIR/payload/lib64"

PROFILE=$(detect_profile)
log "begin profile=$PROFILE"

if [ "$PROFILE" = PMA110 ]; then
    # The engine library is the stock one of ROM 17.0.1.200 plus this module's patches, bound
    # whatever library the device has, so camera app and engine always come from the same ROM.
    ALGO_SOURCE=$MODDIR/payload/algo/libAlgoInterface.so
    if [ -f "$ALGO_SOURCE" ] && [ -f /odm/lib64/libAlgoInterface.so ]; then
        chown root:root "$ALGO_SOURCE" && chmod 0644 "$ALGO_SOURCE" &&
            chcon u:object_r:same_process_hal_file:s0 "$ALGO_SOURCE" &&
            ls -Z "$ALGO_SOURCE" | grep -q ':same_process_hal_file:' &&
            mount --bind "$ALGO_SOURCE" /odm/lib64/libAlgoInterface.so
    fi
    # libmsnativefilter.so: the stock one plus the fisheye / soft-focus / light-flow patches.
    MSNF_SOURCE=$MODDIR/payload/algo/libmsnativefilter.so
    if [ -f "$MSNF_SOURCE" ] && [ -f /odm/lib64/libmsnativefilter.so ]; then
        chown root:root "$MSNF_SOURCE" && chmod 0644 "$MSNF_SOURCE" &&
            chcon u:object_r:same_process_hal_file:s0 "$MSNF_SOURCE" &&
            ls -Z "$MSNF_SOURCE" | grep -q ':same_process_hal_file:' &&
            mount --bind "$MSNF_SOURCE" /odm/lib64/libmsnativefilter.so
    fi
    # Hybrid Mount creates the two backend paths before this phase.
    bind_library libBasicTonePhotoX9.so "$PAYLOAD_LIB/libBasicTonePhotoX9.so"
    bind_library libBasicTonePhotoX10.so "$PAYLOAD_LIB/libBasicTonePhotoX10.so"
    bind_library libBasicTonePhoto.so "$MODDIR/payload/lib64/libBasicTonePhoto.so"
else
    log "PKJ110: X8U keeps its stock algo libraries (except the grain engine bound by post-fs-data.sh) and BasicTone backend"
    for L in libBasicTonePhoto.so libAlgoInterface.so libmsnativefilter.so; do
        log "  $L = $(stat -c %s "/odm/lib64/$L" 2>/dev/null) B (X8U stock 538400 / 60867488 / 7992584)"
    done
    # A soft reboot restarts userspace but not the kernel, so a bind made by an older build
    # survives and would keep feeding X9U libraries to the X8U camera even after the update.
    # libAlgoInterface.so is not detached here: post-fs-data.sh owns its bind now (the master grain
    # engine, see the [PKJ110] native block there) and it runs before this script, so detaching would
    # throw that bind away. Its own bind_native_file unmounts whatever was there first.
    detach_if_bound /odm/lib64/libmsnativefilter.so
    # POP fish-eye opt-in (persist.omnicam.aura.fisheye=1): mount the patched renderer the X9U
    # build ships (Muse's x8u-fix payload, measured working on PKJ110 -- preview and still both
    # carry the lens). The stock X8U renderer has no fisheye shader at all, so without this mount
    # the tile previews flat. Any other value keeps the stock renderer, as before.
    if [ "$(getprop persist.omnicam.aura.fisheye 2>/dev/null)" = "1" ]; then
        MSNF_PKJ="$MODDIR/payload/algo/libmsnativefilter_pkj110.so"
        if [ -f "$MSNF_PKJ" ] && [ -f /odm/lib64/libmsnativefilter.so ]; then
            chown root:root "$MSNF_PKJ" && chmod 0644 "$MSNF_PKJ" &&
                chcon u:object_r:same_process_hal_file:s0 "$MSNF_PKJ" &&
                ls -Z "$MSNF_PKJ" | grep -q ':same_process_hal_file:' &&
                mount --bind "$MSNF_PKJ" /odm/lib64/libmsnativefilter.so &&
                log "PKJ110: fisheye renderer mounted"
        fi
    fi

    # Palette-backend switch, on by default. X8U stock libBasicTonePhoto.so has no palette code,
    # so the 影调/饱和度 panel renders in preview and the JPEG comes back uncoloured; X10's
    # backend carries BasicTonePaletteProcessNext, which is what bakes the palette in. Its
    # loadLut(CamMode, const char*, bool) is already handled by the gr_basictone hook, but master
    # captures still do not take the look on this backend (see the header). Prop is kept short on
    # purpose (PROP_NAME_MAX is 32 including the NUL).
    if [ "$(getprop_safe persist.omnicam.palettebt)" = "1" ] \
        && [ -f "$PAYLOAD_LIB/libBasicTonePhotoX10.so" ]; then
        detach_if_bound /odm/lib64/libBasicTonePhoto.so
        bind_library libBasicTonePhoto.so "$PAYLOAD_LIB/libBasicTonePhotoX10.so"
        log "PKJ110: palette backend X10 bound (gallery palette ON, master-colour capture trade-off)"
    else
        detach_if_bound /odm/lib64/libBasicTonePhoto.so
        log "PKJ110: basic-tone left stock $(md5sum /odm/lib64/libBasicTonePhoto.so 2>/dev/null | cut -d' ' -f1)"
    fi
fi

# Hybrid Mount registers each overlay it creates in KernelSU's umount list, and KernelSU unmounts
# the list for every app whose profile does not turn that off; the profile is set only in the
# manager and KernelSU drops it when the app is reset. The gallery needs these libraries like the
# camera does, and the config binds under /odm/etc are visible to every app anyway, so /odm/lib64
# stays out of the list.
#
# NEVER detach /odm/lib64 as a whole here either (umount /odm/lib64, or a loop over it). mountify
# builds ONE overlay per partition directory out of *all* modules at once, so "unmount /odm/lib64"
# is "unmount everybody's" - it took OPlusHapticsEnhancer (欧加真马达振动增强) down in OmniCam Muse
# until r155: its patched liboplusvibratoreffect.so lives only in that overlay, the module's own
# status page then reported 挂载失败, and because metamount.sh unmounts its tmpfs workspace at the
# end of its run the overlay could not be rebuilt until the next boot. Everything this module
# needs to undo is done per file (detach_if_bound) instead. See docs/HAPTICS_CONFLICT.md in the
# Muse tree.
/data/adb/ksud umount remove /odm/lib64 > /dev/null 2>&1 || true

# OpenGate UI layer, only when post-fs-data.sh inserted its sensor-mode rows (merged/og_ready).
# PMA110 only: the layer is built against X9U's camera.oemlayer.uilayer.so.
if [ "$PROFILE" = PMA110 ] && [ -f "/data/adb/omnicam_opus/merged/og_ready" ]; then
    SOURCE="$MODDIR/payload/og/camera.oemlayer.uilayer.so"
    chown root:root "$SOURCE"
    chmod 0644 "$SOURCE"
    chcon u:object_r:vendor_file:s0 "$SOURCE"
    mount --bind "$SOURCE" /odm/lib64/camera.oemlayer.uilayer.so
fi

# ---------------------------------------------------------------------------------------------
# Put back what other modules need under /odm/lib64.
#
# This module no longer has a system/odm/lib64 subtree (its two BasicTone backends live in
# payload/lib64 and are bound one at a time), so it never shadows a stock name and never needs to
# clear that directory. What remains is the opposite risk: if mountify's merged overlay did not
# run, or was lost, third-party libraries are missing outright. Put them back by hand - a per-file
# bind is exactly what the overlay would have produced and survives anything this module does.
restore_foreign_lib64() {
    for SYSDIR in /data/adb/modules/*/system/odm/lib64; do
        [ -d "$SYSDIR" ] || continue
        OTHER=${SYSDIR%/system/odm/lib64}
        [ "$OTHER" = "$MODDIR" ] && continue
        if [ -f "$OTHER/disable" ] || [ -f "$OTHER/remove" ]; then
            log "foreign lib64 skipped (module disabled): ${OTHER##*/}"
            continue
        fi
        for SRC in "$SYSDIR"/*; do
            [ -f "$SRC" ] || continue
            NAME=${SRC##*/}
            TARGET=/odm/lib64/$NAME
            [ -f "$TARGET" ] || continue
            LIVE_MD5=$(md5sum "$TARGET" 2>/dev/null | cut -d' ' -f1)
            SRC_MD5=$(md5sum "$SRC" 2>/dev/null | cut -d' ' -f1)
            if [ -n "$LIVE_MD5" ] && [ "$LIVE_MD5" = "$SRC_MD5" ]; then
                log "foreign lib64 already active: $NAME (${OTHER##*/})"
                continue
            fi
            chown root:root "$SRC"
            chmod 0644 "$SRC"
            # Mirror the label of the stock file being replaced: that context is the one the HAL
            # opening it is known to accept.
            chcon --reference="$TARGET" "$SRC" 2>>"$LOG" \
                || chcon u:object_r:vendor_file:s0 "$SRC" 2>>"$LOG" || true
            if mount --bind "$SRC" "$TARGET" >>"$LOG" 2>&1; then
                log "foreign lib64 restored: $TARGET (${OTHER##*/})"
            else
                log "foreign lib64 bind FAIL: $TARGET (${OTHER##*/})"
            fi
        done
    done
}
restore_foreign_lib64

log "end profile=$PROFILE"
