#!/system/bin/sh
# PKJ110（Find X8 Ultra）固件代际探测，供模块脚本 source 使用。
#
# 只按原厂库指纹判断；版本号只用于“本模块旧 payload 已经绑定”时把 inode
# 反推回它所属的代际。不能用 ro.build.display.id 单独猜测，因为软重启或热
# 应用后，/odm 中保留的可能是上一代 payload。
#
# 已知原厂指纹：
#   17.0.0.x      libextensionlayer.so  md5 6af236b1dbfae3629c86e8f956d33f77
#   17.0.1.201    libextensionlayer.so  md5 36d10228409c766502b8e67566c6be49
#                 无调色盘 BasicTone  md5 8651fa24fcd4990bafc9a01df3174dd5
#   17.0.2.300    libextensionlayer.so  md5 c9f617b9305e568b785b578a9407fe06
#                 官方调色盘 BasicTone md5 5cc5469c639d266df62ce8f5469a1c5a

pkj_generation() {
    _pkj_ext=$(md5sum /odm/lib64/libextensionlayer.so 2>/dev/null | cut -d' ' -f1)
    _pkj_tone=$(md5sum /odm/lib64/libBasicTonePhoto.so 2>/dev/null | cut -d' ' -f1)
    _pkj_build=$(getprop ro.build.display.id 2>/dev/null)

    case "$_pkj_ext" in
        6af236b1dbfae3629c86e8f956d33f77) echo 17.0.0; return ;;
        36d10228409c766502b8e67566c6be49) echo 17.0.1.201; return ;;
        c9f617b9305e568b785b578a9407fe06) echo 17.0.2.300; return ;;
        # 17.0.1.201 模块 ISZ payload；只在确认不是 300 时映射回 201。
        47db6163f275a0fe2430315d447a6390)
            case "$_pkj_build" in
                *17.0.2.300*) echo 17.0.2.300 ;;
                *) echo 17.0.1.201 ;;
            esac
            return
            ;;
        # 17.0.0.x 模块 ISZ payload。
        6c3d0eb13f2e2dd0efa6e608b5d70b43)
            echo 17.0.0
            return
            ;;
    esac

    # 有些热应用路径可能已经绑定旧 X10 BasicTone；此时 tone 指纹来自模块。
    # extensionlayer 的 300 原厂指纹仍是首选，下面只在它缺失或未知时兜底。
    case "$_pkj_tone" in
        5cc5469c639d266df62ce8f5469a1c5a)
            echo 17.0.2.300
            return
            ;;
        8651fa24fcd4990bafc9a01df3174dd5)
            echo 17.0.1.201
            return
            ;;
        a450fd613bdac306716073e14fd8db38)
            case "$_pkj_build" in
                *17.0.2.300*) echo 17.0.2.300 ;;
                *17.0.1*) echo 17.0.1.201 ;;
                *) echo unknown ;;
            esac
            return
            ;;
    esac

    # 无法读取或完全未知时绝不猜测：调用方会保持 300 官方模式禁用旧 payload。
    case "$_pkj_build" in
        *17.0.2.300*) echo 17.0.2.300 ;;
        *) echo unknown ;;
    esac
}
