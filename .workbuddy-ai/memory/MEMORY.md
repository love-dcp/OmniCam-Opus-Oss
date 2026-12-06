# 项目长期记忆 — OmniCam Opus

## X8U 算法层关键事实（2026-12-05 实测，避免重复踩坑）

- **OpenCL 三层**：`/vendor/lib64/libOpenCL.so` 是 ICD loader（175 个 `cl*` 全是 `br x16` 尾调桩）；`libOpenCL_adreno.so` 是 ICD（strip，只导出 7 个函数，不含 `clCreateKernel`）；真实现是 ICD 内的 `qCLDrvAPI_clCreateKernel`(0x1bd50) / `qCLDrvAPI_clSetKernelArg`(0x1bfd0) / `qCLDrvAPI_clReleaseKernel`(0x1bf00)，`qCLDefaultAPI_*` 是 12 字节失败桩。
- **hybridraw 在 X8U 上不建 OpenCL 内核**（`counters: create=0`，CL 引擎初始化正常）。LCE / 长焦反差 / 超分都在 CPU 路径。→ **改 `conf_tuning_params.json` 的键才是唯一有效路线**，hook CL 内核参数对 X8U 无效。
- **超分不是死代码**：`AISuperResolution::process` 是导出符号，`processCore`(0x786640) 经 PLT 调用；但返回值被丢弃，不能空函数化，只能改上游分支。
- **TMC 键↔偏移**：`+0x1c`=ef1NormPercentile、`+0x20`=faceBackContrastScale、`+0x24`=low20XcontrastScale、`+0x28`=high20XcontrastScale、`+0x2c`=SatuColorScale、`+0x30`=HiZoomGtmScale、`+0x34`=sunsetSatScale、`+0x38`=sunsetBrightScale。**2026-12-06 更正：旧表整表错一格。**
- **这五个标量键对普通拍照没有可测效果**（1x/30x 实测，SatuColorScale=3 都不动饱和度）；它们的消费者是 `JDDEnhancer::updataWeightParams` 与 `ProProcessWeightMapsTele2F/3F::process`（AI 细节 / 长焦权重图），不是 LCE。
- **LCE 已经能关**：`TmcLdrEnhance::enhance` 的第一个 float 参数是 LCE 强度，函数序言 `fmov s15, s0`（`0x1e20400f`）→ 改写成 `fmov s15, wzr`（`0x1e2043ef`）。实现在 `natural_mode.cpp` 的 `applyLce()`（按符号名找函数、前 48 条指令里找唯一的 `fmov sD, s0`），实测中心区拉普拉斯方差 −33 %、全局色调 ±1.7 %，删 `lce_off` 后切一次模式即写回。`status` 里有 `lce:` 一行。
- **长焦反差也走同一条指令**：标志 `tele_contrast_off` + 35 mm 等效焦距 ≥ 230 mm（10×）才清零，广角端写回原值（`naturalSetFocalMm`，焦距来自 `soft_light.cpp` 的 `gFocalMm`）。30× 实测局部反差 −25 %。
- **调参表那五个标量键在库里没有读取点**（按 `GetTMCConfigParams` 重扫确认），改它们对成片无影响；`GetFusionConfigParams` 是另一个函数 `0xca02e0`，不要混。
- **超分仍未解决**：`AISuperResolution::process` 活着、返回值被丢弃，只能改上游分支或钩 `init/process`。
- **改原厂调参表**：`/odm/etc/camera/conf_tuning_params.json` 是 f2fs 独立挂载点，可直接覆盖写；**写完必须** `/system/bin/chcon u:object_r:vendor_configs_file:s0`，否则相机打不开（`EACCES`）→ 退回默认值，实测结果全废。`chmod` 在那条路径上是 EPERM。改前备份到 `work/natural/stock_conf.json`（md5 `fd22f27388d97bfad8123c7aee33b38a`）。
- **自然化副本是自引用的**：`files/jiege/natural/conf_tuning_params.json` 一存在，模块自己的 `open()` 钩子就会把它当成 ODM 表交给包括 `NaturalMode` 在内的所有读表者；所以改 `/odm` 不生效，A/B 必须改副本。**调参表每次相机启动读一次**，改完要重启相机（重启会把变焦复位 1x）。倍率用 EXIF `FocalLengthIn35mmFilm` 判定（668 = 30x）。
- 详见 `docs/NATURAL-LCE-DEEPDIVE.md` 与 `docs/NATURAL.md` 的 2026-12-06 一节。

## 打包前必做的两道检查（用户明确要求，2026-12-05）

**任何出包（`python tools/zip_module.py`）之前，必须先做内存泄漏与卡顿检查；发现问题先修，再打包。** 不允许"先出包、后面再说"。

2026-12-06 补充（见 `docs/PERF-AUDIT.md`）：

- 预览卡顿看 `SurfaceFlinger --timestats` 的**预览层**：`753 帧 / 30.1 fps / droppedFrames 0 / jankyFrames 0` 是健康值；
  另一层少量 `appUnattributedJankyFrames` 属于界面动画，别混在一起看。
- 连拍采样会读到成片缓冲池的高水位（40 张时 161 MB 正常），**必须再看连拍结束后 25 s 的读数**（回落到 40–55 MB 才算没泄漏）。
- `dumpsys meminfo` 偶发被截断，采样要重试，否则序列里出现空洞。
- 探针属性（`persist.omnicam.*probe` / `loglut.preview` / `filldebug` / `natural.srkeep` / `filmtrace`）开着都会逐帧打日志或写文件，
  用户能直接感觉到卡；测完用 `work/natural/clear_props.sh` 清干净。
- 不要在有拍摄任务的设备上跑全盘 `find`：本次把 `com.heytap.accessory` 拖进了系统 ANR。
- 电量低时先停测试（用户 2026-12-06 明确要求）。

检查清单：

1. **内存泄漏**
   - 逐帧/逐次调用的路径上，有没有 `new` / `malloc` / `std::vector` 构造后没有释放、或挂在长生命周期容器里不清理的。
   - 静态/全局容器（`std::unordered_map`、`std::vector`）是否有明确的清理点（`erase` / `clear`），键来自指针或帧对象时尤其要确认"取不到配对释放"的分支。
   - JNI 侧 `GetFloatArrayElements` / `GetByteArrayElements` 是否配对 `Release*ArrayElements`；`NewGlobalRef` 是否配对 `DeleteGlobalRef`。
   - 线程：新建的 `std::thread` / 线程池任务是否有 join 或 detach 的确定路径。
2. **卡顿**
   - 预览/每帧路径上的堆分配（`std::vector`、`new[]`、`std::string` 拼接）能复用就复用（`thread_local` 暂存缓冲），避免每帧 malloc/free 抖动。
   - 每帧路径上避免文件 I/O、`__system_property_get`、正则编译、字符串格式化；这些应缓存或只在状态变化时做。
   - 全局锁：确认锁的持有范围不覆盖重计算；逐帧路径上的 `std::mutex` 只保护指针交换。
   - 大表运算（LUT 立方体 3×n³ float）确认没有不必要的整表拷贝。

运行期验证（设备上）：

```bash
# 连拍 40 张，每 10 张采一次；看 Native Heap Alloc 有没有"回头"
adb shell su -c 'dumpsys meminfo com.oplus.camera | grep -E "Native Heap|Dalvik Heap|TOTAL"'
# 掉帧：用合成器统计，不要用 gfxinfo
adb shell su -c 'dumpsys SurfaceFlinger --timestats -clear'
# …等 20~30 秒…
adb shell su -c 'dumpsys SurfaceFlinger --timestats -dump'
```

判据与坑：

- **内存看"回不回头"，不看"涨没涨"**。相机成片缓冲池前 20 张会涨 60~90 MB，之后回落——只看前 10 张就判泄漏会误判。必须拍到 40 张，看第 40 张是否低于第 20 张。Dalvik 全程应平在 24 MB 左右。
- **`dumpsys gfxinfo` 在相机上不可用**：静态取景时 HWUI 一帧都不重绘，`Total frames rendered` 会是 0，`50th percentile` 会是 4950ms。要看 `SurfaceFlinger --timestats` 的 `droppedFrames` / `jankyFrames`。
- 理光 GR 预览封顶 30 fps、POP 60 fps，是模式管线差异；`droppedFrames=0` 才是"没卡"的证据。
- 屏幕会息屏，息屏后 `--timestats` 只统计到个位数帧。测前 `input keyevent KEYCODE_WAKEUP`，并把 `screen_off_timeout` 调大。

## 其它固定约定

- 版本号：`app/build.gradle.kts` 的 `versionCode` / `versionName` 与 `module/module.prop` 必须同步。
- 签名：`apksigner.bat` 的 `--ks` 必须用 Windows 路径（`C:/Users/Mr-DCP/.android/debug.keystore`），POSIX 路径会找不到。
- 设备纪律：KernelSU 临时 root，用 `su -c`；不重启设备，只 `am force-stop com.oplus.camera`。
- 不得影响其它模式的成片效果（移轴、人像、POP、XPAN、夜景、高像素等）。

## 移轴（2026-12-06，3.2.02）

- 成片花屏的真因是引擎的管线校验：libAlgoProcess.so 的 APSCaptureModeManager::endCapture+0x32f0 处打
  pipeline_cfg_invalid 后 abort。把 hybridraw 摘掉颜色就正常（8-bit NV12），但引擎判定配置非法、必崩；
  不摘就不崩但花屏。**两者不可兼得**，剩下只有改 libAlgoProcess.so 的 trigger 决策表，成本远大于本轮。
- JSON 决策树那条路验死了：设备上那份 pop_port/oplus_camera_preview_decision_config.json 是旧的（无
  PREREQUISITES_TILT_SHIFT_MFNR），按 payload 重铺后颜色仍未改善 → 真正的 trigger 决策在 so 里。
- getSurfaceUseCase 钩子原先挂在 PhotoMode 上，移轴模式覆写了它，钩子从未生效；现在同时挂
  TiltShiftPhotoMode，实测它要 sat_photo_full_size_case（本来就带 yuv），所以不是花屏原因。
- 结论：**移轴模式在 3.2.02 起被隐藏**（payload_pkj110/camera_unit_config 五个模式列表去掉 	ilt_shift_mode，
  预置项 	ilt.shift.photo.support=0，删一次 mode_data.db）。现场验证模式条已消失。恢复步骤见
  docs/TILT-SHIFT.md 18.3。
- 顺手修好但默认关掉：TiltShiftSave 的 erifyMain 回退 + 相机换文件时重烘、重写 JPEG 不再带相机 ICC、
  解码强制 sRGB（柔化也受益）。persist.omnicam.tiltshift.blur=1 可重新打开带子。
