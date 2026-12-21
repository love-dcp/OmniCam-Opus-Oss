#!/system/bin/sh
# 在 init 所在的全局挂载命名空间执行热更新命令。
#
# X8U 的临时 Root 不能硬重启，且普通 su shell 不一定与 init 共用挂载
# 命名空间。仅在当前 ns 与 PID 1 相同时才允许直接执行；KernelSU 的
# `ksud debug su -g`、`nsenter -t 1 -m` 都必须先用真实 namespace 探针
# 验证，不能因为命令返回 0 就把“仅当前 shell 生效”误报成热更新成功。

in_init() {
    _ns_self=$(readlink /proc/self/ns/mnt 2>/dev/null || true)
    _ns_init=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
    if [ -n "$_ns_self" ] && [ "$_ns_self" = "$_ns_init" ]; then
        "$@"
        return $?
    fi

    _ns_cmd=
    _ns_safe=1
    for _ns_arg in "$@"; do
        case "$_ns_arg" in
            ""|*[!A-Za-z0-9_./-]*) _ns_safe=0; break ;;
        esac
        _ns_cmd="${_ns_cmd}${_ns_cmd:+ }${_ns_arg}"
    done

    if [ "$_ns_safe" = "1" ] && [ -n "$_ns_init" ]; then
        for _ns_ksud in /data/adb/ksud /data/adb/ksu/bin/ksud; do
            [ -x "$_ns_ksud" ] || continue
            _ns_probe=$(
                printf '%s\n' 'readlink /proc/self/ns/mnt' |
                    "$_ns_ksud" debug su -g 2>/dev/null |
                    tr -d '\r' |
                    awk -v want="$_ns_init" '$0 == want { ok = 1 } END { print ok + 0 }'
            )
            if [ "$_ns_probe" = "1" ]; then
                printf '%s\n' "$_ns_cmd" | "$_ns_ksud" debug su -g
                return $?
            fi
        done
    fi

    if command -v nsenter >/dev/null 2>&1 && [ -d /proc/1/ns/mnt ] &&
       nsenter -t 1 -m -- true >/dev/null 2>&1; then
        nsenter -t 1 -m -- "$@"
        return $?
    fi

    if [ -z "$_ns_init" ]; then
        echo "in_init: 无法读取 /proc/1/ns/mnt，拒绝在未知挂载命名空间中热更新" >&2
    else
        echo "in_init: 无法进入 init 挂载命名空间，拒绝继续（不会把局部挂载误报为成功）" >&2
    fi
    return 1
}
