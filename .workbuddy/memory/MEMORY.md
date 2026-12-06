# OmniCam-Opus 项目长期记忆

## 操作纪律（优先于一切技术步骤）

- **未经用户明确同意，不得重启手机（`adb reboot` / `reboot` / `stop; start` 都算）。**
  - 2026-11-29 曾为清除临时 bind 挂载直接 `adb reboot`，违反下面第 5 条；事后 root 侥幸还在，但这个动作本身不允许再出现。
  - 清挂载的替代做法：`am force-stop com.oplus.camera` + `killall cameraserver` 后 `umount -l`；若 `umount` 报 `Operation not permitted`（命名空间不同），**停下来问用户**，不要自行重启。

## 协作约定

- **Muse 版代码在 `E:\OmniCam-Muse-main`**（`/e/OmniCam-Muse-main`）。要查「Muse 版修过什么」直接去那里，
  不要拿本仓库 `work/muse_r580/` 那几个拷贝当全貌 —— 那只是当年搬过来的片段。Muse 的 `docs/` 里通常
  已经有完整实验记录，移植前先读，比重新实验快得多。
- 移植前先确认符号：本仓库 `assets/symbols.json` 常常已经带着 Muse 那批符号（r580 移植时整段搬过），
  只缺 Java 与入口调用。用 `grep` 找符号时注意别被超时打断后当成「不存在」。
- **移轴成片（2026-12-04 复核，结论已改）**：app 侧一直是完整的 —— `ApsProcessor.getAlgoFromApp`
  原生就加 `aps_algo_tilt_shift`（`mbTiltShiftOpen && mTiltShiftBlurValue>0`），tag 的 7 个 tilt 字段齐全。
  坏的是**原厂移轴模式的成片渲染本身**：花屏（绿/橙假色），且与 tilt 节点、`libCaptureBokeh.so`、
  tilt 参数、我们的模块都无关 —— 模块 hook 全关（解绑 `camera_unit_feature_config.protobuf`，
  水印变回 OPPO Find X8 Ultra）后一样花屏。`tiltfix=mfnr` 只是让整条 APS 成片管线被跳过才不花屏。
  **注意 meta 的 `KEY_CAPTURE_ALGO_LIST`（`createMetaItemInfo(tag)`）与 `getAlgoFromApp` 是两份清单**，
  别再拿前者判断"引擎有没有收到 tilt"。详见 `docs/TILT-SHIFT.md` §14。
- **判「某函数有没有被引用」不要用"文件里搜 8 字节指针"**：so 里的函数指针走
  `R_AARCH64_ABS64` / `GLOB_DAT` 重定位，磁盘上恒为 0。先解 `.rela.dyn` 再查槽。
  注意本项目的 `.rela.dyn` 很多是 **APS2 打包格式**（`sh_type=0x60000002`，
  `"APS2"` + sleb128 count + sleb128 offset），按 24 字节硬解全是垃圾 →
  用 `work/aps_deep/prelocs.py`；引用扫描用 `xref3.py`（`xref2.py` 不缩放 ldr 的 imm12，会漏检）。

## 设备：OPPO Find X8 Ultra（PKJ110）

- **这台机器用的是临时 root（temporary root），绝对不能硬重启。**
  - 硬重启（`adb reboot`、`reboot`、长按电源重启、关机再开机）会掉 root，KernelSU 内核侧随之失效，`su` 直接变成 `su: inaccessible or not found`。
  - 需要重启时只能用**软重启**：只重启框架层，例如 `adb shell su -c 'stop; start'`（或 `setprop ctl.restart zygote`），保留内核不动。
  - 掉 root 后 `/data/adb/*` 全部变成 Permission denied，模块（`ricoh_pop_x9u`）不会执行 `post-fs-data.sh`，`/odm/etc/camera/filters_lut` 会退回原厂 157 条，所有绑定失效。
  - 恢复 root 需要用户手动执行临时 root 流程（不要假设能自己恢复）。

- 模块 id：`ricoh_pop_x9u`；模块 APK 包名 `local.jiege.camera`（显示名 Opus 3.1.3）。
- 相机包：`com.oplus.camera`，版本 7.006.352（17.0.1.201），启动 Activity 是 `com.oplus.camera/.Camera`。
- 屏幕 **1080x2376**（`wm size` 实测），点击坐标按这个算；截图 487 宽时换算系数 ≈2.217。
- 相机 APK 反汇编工作副本：`work/cam352/`（`dex/` + `txt/` + `idx_cam352.pkl` 符号索引）。
- **OCS/APS 的 Java 层不在相机 APK 里**，在 `/product/framework/com.oplus.camera.unit.sdk.jar`
  （dex-in-jar，5,353,759 B）。`com.oplus.ocs.camera.producer.mode.*`、`consumer.ApsProcessor`、
  `common.util.CameraRequestTag/ParameterKeys` 都只在那里 —— 在 `base.apk` 的 dex 里 grep 不到是正常现象，
  别据此判「类不存在」。拉取：`MSYS_NO_PATHCONV=1 adb pull /product/framework/com.oplus.camera.unit.sdk.jar …`
  （不加 `MSYS_NO_PATHCONV` 会被 Git Bash 改成 `C:/Program Files/...` 而失败）。
- 改 Hook 代码：`adb install -r module/omnicam-muse-Opus-<版本>.apk` → `force-stop` 相机重开即可。**LSPosed 从已安装的 app 读模块**（`/data/app/.../local.jiege.camera/base.apk`），不是模块目录里那个副本——模块目录里的 APK 只是给 `customize.sh` 刷入时装的。
- 改脚本 / 绑定 / payload：**不需要任何重启**，跑 `sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh`（停相机与 `vendor.camera-provider` → 重放 `post-fs-data.sh` → md5 校验）。软重启只重启用户态、**不会**重跑 init 的 `post-fs-data`，刷新不了绑定。
- 录像落盘有延迟：停录后立刻 `ls` 常常看不到，要等 20 秒左右再查。


## 理光 GR 调节阶梯（3.1.95，更正 3.1.94 的结论）

- **GR 树的三张表是逐通道曲线**（3 个平面，输出 R 随输入 R、G 随 G、B 随 B）。
  模块早期 payload 的九张全是「同一条曲线」，所以颜色改不动——这半仍然成立。
- **但 SC 在 GR 渲染里只被当亮度曲线用，三通道差异会被丢弃。**
  判定实验：九张 SC 全改成「R 通道减半」，实测 R 97.7→92.1 的同时 B 117.8→98.6 一起掉。
  所以靠 SC 改饱和度这条路不成立；3.1.94「饱和度修好了」是误判（那是原厂表整体压暗带来的对比度变化）。
  真正改色度的是 CWCM（色相 215°→236° 正常），它由 `iCoWa`/`iCyMa` 驱动，没有饱和度维度。
- **原厂 SC/CWCM 不能直拷**：原厂表是给原厂影调树配的，而 GR 的 LMT 也提亮，叠起来黑位开两次 →
  白雾、颜色发灰。实测黑位 0.076、暗部只占 5.0%（模块原表 0.035 / 26.2%）。
  修法：只借通道分离、亮度还给模块表 —— `new_c(x) = payload_c(x) + (stock_c(x) - mean_c stock_c(x))`。
  反序（`原厂(模块(x))`）会复现白雾。
- **饱和度（3.1.96 起预览生效）**：GR 树 SAT 轴只换 SC 表、引擎只读亮度，故改在**预览合成表**上做：
  `Lut3dDataManager.p()` 合成 64³ 表（字段 `c`，786432 float，交错 RGB）后，`GrToneParams` 就地做
  `out = luma + (c-luma)*(1+0.8*v/40)`（v 是 x2 的 −40..40）。三个必须知道的点：`p()` 值没变也会被调用
  （用采样指纹判是否真重建，否则干净副本被污染、叠两次）；离开 GR 相机不重算表（留 `pristine`，`Lut3d.load`
  看到非 gr 时写回并置脏位 `i`/`j`）；成片不吃这张表（仍走 APS+BasicTone，未做）。
- 现状：36 张表（SC+CWCM × 16/32）全由 `work/grladder.py` 生成，基线 `work/orig_payload`（git 恢复的原表）。
  **换 payload 前先跑 `python work/grladder.py --check`**：看「黑位」是否等于 payload、「通道差」是否非 0。
- 量 GR 参数用 `persist.omnicam.grsat` / `grhue`，别用点按参数条：图标与行位置随状态漂移，
  很容易点到模式条换模式，量出来的「没反应」全是假阴性（本轮踩过）。
- **重启相机后默认回到「照片」模式**，别假设还在 GR。确认方法：`python work/grbar.py <截图>`，
  它读模式条像素并打印每个标签的 x 范围与是否选中（文字带固定在本机 y=2150..2210，中心 2178）。
  模式条每次切换都会滚动，所以**点完必须重新读一遍**，不能用上一次的坐标连点。
