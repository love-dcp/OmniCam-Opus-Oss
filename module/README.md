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

刷入时安装包内 APK 会通过 `pm install -r -d` 更新，结果写入 `install.log`；签名不一致等失败会中止刷入，不留下半安装模块。设备已经完整启动时，`customize.sh` 会自动停止相机、相册与 `vendor.camera-provider`，在 init 的全局挂载命名空间运行 `apply-now.sh`，成功后再恢复 provider。**这不是硬重启流程。**

X8U 是临时 Root 且未解锁 BL，硬重启会掉 Root；X9U 虽然已永久 Root，也使用同一套原位更新流程。软重启只重启用户态，不会重新执行 `post-fs-data`，不能代替热重放。`apply-now.sh` 会完整运行 `post-fs-data.sh` 与 `post-mount.sh`，最终同时校验内容和 SELinux 标签；任何一步失败都会保持相机关闭并返回非零，不会把仅供当前 Shell 可见的挂载报成成功。管理器卡片的“执行”按钮也调用同一流程。

模块同时识别 Mountify、NoMount Suite、Hybrid Mount 与 OverlayFS。Mountify 保留逐文件/逐目录 bind；其余三类在模块目录生成真实的 `system/odm`、`system/vendor` 运行期树，再按元模块能力接管，漏挂时逐文件回退。完整机制、边界与卸载流程见 [`docs/METAMODULE-COMPATIBILITY.md`](../docs/METAMODULE-COMPATIBILITY.md)。

`post-fs-data.sh` 重建资源前只解除来源属于本模块的旧挂载/NoMount 规则，再从原厂目录合并资源。合并目录建在 `/data/adb/omnicam_opus/merged`，不放在会被原位更新整体替换的模块目录里。设置保存后通常由 Hook 立即读取；需要重放系统侧文件时使用“执行”按钮或 `apply-now.sh`。

## 卸载

管理器里删除模块即触发 `uninstall.sh`，按两种情形分流（移植自 OmniCam Muse）：

- **原位更新**：`customize.sh` 在刷入前写下 `/data/adb/.omnicam_opus_update`，`service.sh` 首次开机后清除；标记存在时只清本模块写进相机/相册的键与暂存目录，**不卸载设置应用**，否则每次更新都会丢用户设置。
- **真正删除**：`uninstall.sh` 引用 `uninstall_full.sh` 做完整清理——本模块的按文件绑定（`/odm/etc/camera/*`、`/odm/lib64/*`、`/vendor/lib64/camera/components/*`）、`/data/adb/omnicam_opus` 合并目录、相机与相册的暂存数据、`override_config_data.xml` 的 9 个键、相册的 `is_camera_gr_supported`、`persist.omnicam.*`、`/data/local/tmp/monopan` 与 `monopan_helper` 进程。设置应用默认保留（只清数据）以保住 LSPosed 登记，`OMNICAM_PURGE_APP=1` 才是真删。

**不整块卸载 `/odm/lib64`**：Mountify 会把多个模块合并到同一覆盖层，整块卸载会连带撤掉其它模块的库。卸载只解绑来源已确认属于本模块的目标，并删除来源属于本模块的 NoMount 规则；Hybrid Mount / OverlayFS 中为缺失目标补建、且指纹仍与本模块一致的文件也会单独清理。`post-mount.sh` 只从 KernelSU 自动卸载名单里移除实际存在的 `/odm` 挂载点，这不是 `umount`，也不会触碰其它分区。

卸载时会调用活动元模块的官方入口：Hybrid VFS 使用 `hybrid-mount runtime unload`，OverlayFS 使用 `metauninstall.sh` 清理它的内容镜像。Hybrid Mount 的 Magic/Overlay 后端由上游规定必须重启重建，无法只热卸载本模块；脚本会识别该限制、保留模块源并返回失败。X8U 若要求全程无硬重启卸载，应采用 NoMount、Mountify、OverlayFS 运行期回退，或让 Hybrid Mount 为本模块使用 VFS 后端。清理未确认时不会删除状态目录和指纹清单，禁止把失败报告成卸载完成。

诊断：`bind.log`（运行期树、清理与设备识别）、`mount.log`（元模块校验和库挂载）、`install.log`（APK 安装及热更新结果）。`apply-now.sh --check` 只读打印当前每条目标的内容来源和挂载来源，不改设备。
