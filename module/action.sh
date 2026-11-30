#!/system/bin/sh
# action.sh -- what the module card's 执行 button runs (KernelSU: `ksud module action ricoh_pop_x9u`).
#
# KernelSU only shows that button when this file exists, which is why the MUSE port has one and
# this module did not. What it does is the same thing there: replay the boot-time bindings in the
# init mount namespace and reopen the camera, so a changed script, payload or new APK build is
# picked up without rebooting the phone. This device runs a temporary root, so a reboot is not an
# option -- see apply-now.sh for why a soft reboot would not replay the binds either.
#
#   sh action.sh            replay the bindings, then reopen the camera
#   sh action.sh --check    report only, change nothing (same as apply-now.sh --check)
#   sh action.sh --release  undo the bindings and stop the helper (the 卸载 button's first half)
#
# The release path exists because KernelSU removes /data/adb/modules/<id> at the next boot only:
# running it marks the module for removal *and* drops its mounts right away, so the phone is back
# on the stock trees immediately and the removal completes on the next start.

MODDIR=${0%/*}
CHECK=0
RELEASE=0
for ARG in "$@"; do
    case "$ARG" in
        --check)   CHECK=1 ;;
        --release) RELEASE=1 ;;
        *) echo "unknown option: $ARG" >&2; exit 2 ;;
    esac
done

if [ "$(id -u)" != "0" ]; then
    echo "need root" >&2
    exit 1
fi

# The binds have to land in pid 1's mount namespace, otherwise only this shell sees them.
in_init() {
    if command -v nsenter > /dev/null 2>&1 && [ -d /proc/1/ns/mnt ]; then
        nsenter -t 1 -m -- "$@"
    else
        "$@"
    fi
}

if [ "$RELEASE" = 1 ]; then
    echo "releasing bindings"
    in_init sh "$MODDIR/uninstall.sh"
    # Mark for removal so KernelSU finishes the job on the next start.
    : > "$MODDIR/remove"
    echo "module marked for removal; nothing is rebooted by this script"
    exit 0
fi

echo "replaying bindings from $MODDIR"
if [ "$CHECK" = 1 ]; then
    in_init sh "$MODDIR/apply-now.sh" --check || exit 1
    exit 0
fi
in_init sh "$MODDIR/apply-now.sh" || exit 1

# apply-now.sh stops the camera and leaves it stopped; the button reopens it like MUSE's does.
am start -n com.oplus.camera/.Camera > /dev/null 2>&1 || true
echo "done: bindings replayed, camera reopened"
