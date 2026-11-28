# OmniCam-Opus 项目长期记忆

## 设备：OPPO Find X8 Ultra（PKJ110）

- **这台机器用的是临时 root（temporary root），绝对不能硬重启。**
  - 硬重启（`adb reboot`、`reboot`、长按电源重启、关机再开机）会掉 root，KernelSU 内核侧随之失效，`su` 直接变成 `su: inaccessible or not found`。
  - 需要重启时只能用**软重启**：只重启框架层，例如 `adb shell su -c 'stop; start'`（或 `setprop ctl.restart zygote`），保留内核不动。
  - 掉 root 后 `/data/adb/*` 全部变成 Permission denied，模块（`ricoh_pop_x9u`）不会执行 `post-fs-data.sh`，`/odm/etc/camera/filters_lut` 会退回原厂 157 条，所有绑定失效。
  - 恢复 root 需要用户手动执行临时 root 流程（不要假设能自己恢复）。

- 模块 id：`ricoh_pop_x9u`；模块 APK 包名 `local.jiege.camera`（显示名 Opus 3.1.1）。
- 相机包：`com.oplus.camera`，版本 7.006.352（17.0.1.201），启动 Activity 是 `com.oplus.camera/.Camera`。
- 屏幕 **1080x2376**（`wm size` 实测），点击坐标按这个算；截图 487 宽时换算系数 ≈2.217。
- 相机 APK 反汇编工作副本：`work/cam352/`（`dex/` + `txt/` + `idx_cam352.pkl` 符号索引）。
- 改 APK 后上机的最小步骤：`adb install -r module/omnicam-muse-Opus-3.1.1.apk` → push 到 `/data/local/tmp` → `su -c cp` 到 `/data/adb/modules/ricoh_pop_x9u/omnicam-muse-Opus-3.1.1.apk`（LSPosed 从模块目录读模块本体）→ `force-stop` 相机重开。只有改 `post-fs-data.sh`/绑定/payload 才需要重启（且只能软重启）。
- 录像落盘有延迟：停录后立刻 `ls` 常常看不到，要等 20 秒左右再查。

