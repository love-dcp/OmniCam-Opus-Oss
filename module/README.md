# OmniCam Opus 模块

目标设备：**PMA110 / Find X9 Ultra**（相机 7.006.103）与 **PKJ110 / Find X8 Ultra**（相机 7.006.123）。KernelSU 模块（ID `ricoh_pop_x9u`）配一个 LSPosed APK `omnicam-muse-<版本>.apk`，包名 `local.jiege.camera`。LSPosed 作用域：系统框架、相机、相册。

两个设备共用一套脚本与 APK，**开机识别机型**：`PMA110` 用 `payload/`（全套配置、ISP、gamma、音频策略、ISZ 与 OpenGate 行），`PKJ110` 用 `payload_pkj110/`（X8U 自己的三份配置 + 调色盘资源）并保持 X8U 原厂算法库——只把 BasicTone 换成 X10 后端，否则调色盘的影调/饱和度进不了成片。功能对照与理由见 [`docs/X8U.md`](../docs/X8U.md)。

## 功能

- 理光 GR：GR 模式、影调、焦距条、快照对焦、相机与相册水印。
- POP：复古相机模式及资源、高像素；滑杆进成片，成片走 Ultra HDR。
- X10：清透、琥珀滤镜，调色盘及其成片调度（后置、人像、前置）。
- 大师模式：大师滤镜补全（徕卡 M9、富士 Rec.709 LUT，霓虹、和光），大师色彩（HNCS、Lumix、胶片、Canon、Darktable、Leica M9、Leica M240）。
- 自然模式、哈苏超清、普通模式 25MP 解禁、移轴模式、快门声。
- 设置在桌面或 LSPosed 中打开 APK。

X9 Ultra 专属、在 X8 Ultra 上不加载的：移轴模式、专业视频 OpenGate、哈苏超清 200MP 人脸门禁。

各功能的原理与涉及文件见 `docs/MODULE.md`。

## 安装与回退

刷入模块并重启：刷入时模块安装包内 APK（`pm install -r -d`，结果写入模块目录的 `install.log`，签名不一致等失败不卸载已装应用），重启后相机、相册和系统框架都加载新版。同 ID 的模块原位更新。停用模块并重启即回退全部挂载。设置保存后相机下次读取即生效；快门声设置在铃声模式变化或重启相机后生效。

**不需要硬重启**（本测试机是临时 root，硬重启会掉 root）。刷入后想让新脚本立刻生效，跑一次 `apply-now.sh`：它先停相机与 `vendor.camera-provider`，把 `post-fs-data.sh` 原样重放（解绑旧挂载 → 重新合并资源 → 重新绑定），再按 md5 逐项校验。之所以需要它：`post-fs-data.sh` 只在真实开机时执行，而软重启（`setprop ctl.restart zygote`）只重启用户态、**不会**重跑 init 的 `post-fs-data` 触发器，四条从模块目录直接绑的目标（PKJ110 的三份配置 + `com.qti.stats.caflogicaldriver.so`）会一直服务着被删除的 inode。Hook 代码不在其中：LSPosed 从**已安装**的 `local.jiege.camera` 读模块，`adb install -r` + 强停相机即生效。

`post-fs-data.sh` 重建资源前，先延迟卸载本模块在 `/odm/etc/` 的配置与资源绑定，再从原厂目录合并资源，支持 KSU 软重启时重复执行。合并目录建在 `/data/adb/omnicam_opus/merged`（不能在模块目录里：原位更新会连源目录一起删掉，绑定会读到已删除的 inode）。`/odm/lib64` 的库挂载由 Hybrid Mount 与 `post-mount.sh` 管理。

## 卸载

管理器里删除模块即触发 `uninstall.sh`，按两种情形分流（移植自 OmniCam Muse）：

- **原位更新**：`customize.sh` 在刷入前写下 `/data/adb/.omnicam_opus_update`，`service.sh` 首次开机后清除；标记存在时只清本模块写进相机/相册的键与暂存目录，**不卸载设置应用**，否则每次更新都会丢用户设置。
- **真正删除**：`uninstall.sh` 引用 `uninstall_full.sh` 做完整清理——本模块的按文件绑定（`/odm/etc/camera/*`、`/odm/lib64/*`、`/vendor/lib64/camera/components/*`）、`/data/adb/omnicam_opus` 合并目录、相机与相册的暂存数据、`override_config_data.xml` 的 9 个键、相册的 `is_camera_gr_supported`、`persist.omnicam.*`、`/data/local/tmp/monopan` 与 `monopan_helper` 进程。设置应用默认保留（只清数据）以保住 LSPosed 登记，`OMNICAM_PURGE_APP=1` 才是真删。

**不整块卸载 `/odm/lib64`**：mountify 把所有模块合并成一块 overlay，整块卸载会连带撤掉 `OPlusHapticsEnhancer`（欧加真马达振动增强）的 `liboplusvibratoreffect.so`。卸载只按文件解绑本模块自己的目标，`post-mount.sh` 末尾再用 `restore_foreign_lib64` 把其它模块 `system/odm/lib64` 里的库按需补回。

诊断：`bind.log`（配置与资源绑定、设备识别、X8U 原生补丁的指纹命中）、`mount.log`（库挂载）、`install.log`（APK 安装）。`apply-now.sh --check` 只读打印当前每条目标从哪挂来，不动设备。
