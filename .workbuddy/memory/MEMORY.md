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
- 改 Hook 代码：`adb install -r module/omnicam-muse-Opus-<版本>.apk` → `force-stop` 相机重开即可。**LSPosed 从已安装的 app 读模块**（`/data/app/.../local.jiege.camera/base.apk`），不是模块目录里那个副本——模块目录里的 APK 只是给 `customize.sh` 刷入时装的。
- 改脚本 / 绑定 / payload：**不需要任何重启**，跑 `sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh`（停相机与 `vendor.camera-provider` → 重放 `post-fs-data.sh` → md5 校验）。软重启只重启用户态、**不会**重跑 init 的 `post-fs-data`，刷新不了绑定。
- 录像落盘有延迟：停录后立刻 `ls` 常常看不到，要等 20 秒左右再查。

