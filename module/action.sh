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
# When the manager's 卸载 button has marked the module for removal (the remove file exists),
# the 执行 press runs the full cleanup instead -- MUSE's two-press uninstall flow.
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

# 热重放必须落在 PID 1 的挂载命名空间。公共实现会在执行前比较真实
# namespace，无法进入时直接失败，绝不在隔离 Shell 中“假成功”。
if [ ! -f "$MODDIR/namespace.sh" ]; then
    echo "namespace.sh missing next to action.sh" >&2
    exit 1
fi
. "$MODDIR/namespace.sh"

# The 卸载 button in the manager marks the module with this file. With it up, the 执行 press
# means "finish the uninstall" -- MUSE's two-press flow (first press prepares, the second one
# wipes everything): run the full cleanup instead of replaying the binds. Without the file the
# 执行 button stays the everyday replay, which is what it is for.
if [ -f "$MODDIR/remove" ]; then
    echo "检测到模块已标记卸载 —— 第二次按压，执行完全清理"
    if ! in_init sh "$MODDIR/uninstall.sh"; then
        echo "完全清理解绑失败" >&2
        exit 1
    fi
    echo "清理完成：绑定已卸载，相机/相册数据已复原"
    if [ "${OMNICAM_PURGE_APP:-0}" = "1" ]; then
        echo "设置应用已卸载（OMNICAM_PURGE_APP=1）"
    else
        echo "设置应用已保留，仅清空其数据（默认策略，保住 LSPosed 登记）"
    fi
    echo "绑定已即时清理；模块目录由 KernelSU 在下次真正启动时删除"
    echo "X8U 临时 Root 不要为删除模块而硬重启；可直接重刷模块覆盖或手动删除目录"
    exit 0
fi

if [ "$RELEASE" = 1 ]; then
    echo "releasing bindings"
    if ! in_init sh "$MODDIR/uninstall.sh"; then
        echo "解绑失败，模块未标记删除" >&2
        exit 1
    fi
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
