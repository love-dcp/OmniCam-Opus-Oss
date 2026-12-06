# 移轴模式（tilt-shift）：X8U 恢复记录

> 2026-12-03。触发问题：「更多里面的移轴不见了」。
> 结论：**入口已修好并实机验证；成片模糊仍缺一环**，卡点与证据见第 4 节。

---

## 1. 根因：不是相机坏了，是模块脚本自己关掉的

`module/service.sh` 里移轴那一段被整块塞进了 PMA110 分支：

```sh
if [ "$PROFILE" = PMA110 ]; then
    set_config com.oplus.feature.tilt.shift.photo.support 1
    if [ ! -f "$TILT_MARK" ] && ... ! grep -aq tiltShift "$TILT_DB"; then
        rm -f "$TILT_DB" ...
    fi
fi
```

`git show 2f8d67b^:module/service.sh`（X8U 移植提交之前）里 `set_config com.oplus.feature.tilt.shift.photo.support 1`
是**无条件执行**的。所以时间线是：

1. 旧模块：PKJ110 上标志也开着 → 建库时 `tiltShift` 进表 → 移轴在「更多」里；
2. `2f8d67b` 之后：标志只在 PMA110 设，但旧库还在，行是**残留**的，一时看不出；
3. 后来 PKJ110 又加了 `mode_db_reset_retro_gr`（为补回 `retroCamera`/`gr`）→ **删库重建**；
4. 重建时标志是关的 → `tiltShift` 行被永久丢掉。

设备实测（修复前）：

| 项目 | 值 |
|---|---|
| `getprop \| grep -i tilt` | 空 |
| `override_config_data.xml` | 只有 `retro.camera.support`，无 `tilt.shift.photo.support` |
| `mode_data.db` 的 `mode_info` | 21 行，`retroCamera`(42) + `gr`(39) 都在，**无 `tiltShift`** |

第 3 步的指纹完全吻合脚本注释「重建后 21 行、含 42/39」。

**顺带纠正一个过时结论**：`docs/X8U.md` 原写「移轴不提供，X8U 那套配置来自 Muse（不含移轴）」。
实际 `module/payload_pkj110/camera_unit_config` 带 **7 行 `tilt_shift_mode`**（与 X9U 同数量），
`camera_unit_feature_config.protobuf` 有 `com.oplus.camera.feature.tilt.shift`，
`oplus_camera_algo_switch_config` 里 `aps_algo_tilt_shift` 在 3 个相机块里都是 1。
配置侧早就齐了，只是标志没开。

---

## 2. 已改的四处

| 文件 | 改动 |
|---|---|
| `module/service.sh` | `set_config com.oplus.feature.tilt.shift.photo.support 1` 与 tilt 的库重建移出 PMA110 分支，两种机型都执行；标记改名 `tilt_db_reset` → `tilt_db_reset_both`，让老安装也能重建一次 |
| `app/.../ModuleEntry.java` | `if (x9u) TiltShiftCapture.installCamera(...)` → 无条件 `Log.guard(...)`，X8U 也装 |
| `tools/patch_tilt_mfnr.py` | 新增 `patch_pkj110()`：X8U 决策树没有 `PREREQUISITES_PRIVACY_NOLINT`，改为把节点插在 `PREREQUISITES_VIDEO` 之后、链回到 `PREREQUISITES_QUADCFA`；`patch()` 与 `patch_pkj110()` 都改成幂等，并把旧参数名就地改写 |
| `module/payload_pkj110/pop_decision.json`、`unlock25mp/oplus_camera_preview_decision_config.json` | 写入 `PREREQUISITES_TILT_SHIFT_MFNR` 节点 |

`patch_pkj110` 用花括号配对定位节点（跳过字符串），只插入文本、不重新序列化整个 JSON ——
直接 `json.dump` 会把 `120.1000` 写成 `120.1`，虽然数值等价，但没必要动那份 362 KB 的文件。

---

## 3. 实机验证（PKJ110，模块 3.1.60-586）

### 3.1 入口恢复 ✓

```
OCAM_DataBaseOperator: add, modeInfoList: [... ModeInfo: [mName: tiltShift, mbSupportEdit: true,
    mPosition: position_mode_panel, mRank: 13, mId: 24, mbSupportFront: false] ...]
OCAM_FeatureManager: updateConfigure, ... com.oplus.camera.feature.tilt.shift ...
    modeName: tiltShift, targetCameraId: 12, cameraType: rear_sat, modeNameToCameraUnit: tilt_shift_mode
```

底部模式条出现「移轴」，取景画面有模糊带与右侧调整手柄（用户反馈「刚点开时有预览动画效果」，与日志一致）。

### 3.2 拍照算法清单注入 ✓

```
TiltShift: tilt-shift capture algorithm added [aps_algo_hybridraw, aps_algo_oplus_segment,
    aps_algo_fb_hdr_convert, aps_algo_tilt_shift, aps_algo_rotate_mirror, aps_algo_upscale,
    aps_algo_watermark]
```

`TiltShiftCapture` 两个钩子都装上了（`Log.guard` 没有 "unavailable" 记录）。
注意：之前判断「`com.oplus.ocs.camera.*` 类名在 APK 里搜不到所以钩子是死代码」是**错的** ——
`TiltShiftCapture` 实际工作正常，类名搜索失败是因为 APK 里该类名只以 `source_file_idx` 形式存在。

### 3.3 成片仍无移轴模糊 ✗

拍了三张（`IMG20261203170551 / 170721 / 170925`），尺寸 3244×5132（移轴模式自己的输出尺寸，
与普通 4928×6560 不同，说明模式确实生效），但画面上下**没有模糊带**，全幅清晰。

---

## 4. 剩余卡点：决策节点不生效

### 4.1 参数名原来是错的

原始节点条件（X9U 那份也是）用的是：

```json
"not_eq": ["paramsHolder->tiltshift_open", 0]
```

实测：**`tiltshift_open` 在相机 APK 里根本不存在**（全 dex 搜索 0 命中），
拍照请求里真正的字段是 `tilt_shift_type`（`classes33.dex` 里能找到，日志里 `tilt_shift_type, 1`）。
所以这个条件永远不成立 → 移轴照片一直落到 HybridRaw → `tiltShiftProcess` 只吃 NV21/YUV_420_888，
拿到 10-bit 缓冲就跳过 → 成片没有模糊。

已把 6 份决策文件里的参数名统一改成 `paramsHolder->tilt_shift_type`。

### 4.2 但改了参数名仍然不命中

改完重拍，拍照清单里依然有 `aps_algo_hybridraw`，`hybridraw` 日志 2638 行 → 还是走 HybridRaw。

做了两次定位测试（都在改完参数名之后）：

| 测试 | 节点条件 | 结果 | 推论 |
|---|---|---|---|
| A | `and{ captureMode==REAR_NORMAL, tilt_shift_type!=0 }` | 仍走 HybridRaw | 条件没满足 |
| B | `null`（恒真） | 仍走 HybridRaw（688 行） | **节点没被求值**，或决策文件没被读取 |

B 的意义：恒真节点如果生效，任何非视频拍照都会走 `ALGO_MFNR`、`aps_algo_hybridraw` 就该消失。
它没消失 → 说明这份决策文件对**拍照决策**没有影响。

### 4.3 下一步要查的三个方向

1. **决策文件到底是不是这一份**。
   `/odm/etc/camera/config/oplus_camera_preview_decision_config.json` 是**加密容器**（头 `01 01`），
   `pop_path_remap.cpp` 在 `destExists(kAppDecision)` 时把该路径重映射到
   `/data/user/0/com.oplus.camera/files/pop_port/oplus_camera_preview_decision_config.json`。
   重映射本身无条件，但要确认拍照决策确实走 `ApsPreviewDecisionByJsonTree` 读这个路径，
   而不是另一份（例如带 `unlock25mp` 前缀的变体、或 APS 侧另有一份）。
   验证办法：在节点里放一个**会改变行为但无害**的标记（比如把 `PREREQUISITES_VIDEO` 的
   `childMode` 换成一个明显不同的算法名），看日志里是否出现未知算法报错 —— 出现即证明文件被读。
2. **链的入口是不是 `PREREQUISITES_VIDEO`**。
   X9U 的节点插在 `PREREQUISITES_PRIVACY_NOLINT` 之后（数组第 2 个），X8U 我插在
   `PREREQUISITES_VIDEO` 之后（第 2 个）。如果引擎不是按 `nextMode` 链走、而是按数组顺序扫第一个命中的，
   那插入位置没问题；如果入口节点名是硬编码的，可能要插到别的名字后面。
   X8U 的链是：`VIDEO → QUADCFA → MFNR_CHDR → EDOF → HYBRIDRAW → TURBO_HDR → FLASH →
   BOKEH_HR → BOKEH_NOLINT → FRONT_BOKEH_HR → FRONT_BOKEH_NOLINT → TIMELAPSE_PRO → NORMAL`。
3. **换一条不依赖决策树的路**（更稳）。
   既然 `TiltShiftCapture` 已经能改拍照算法清单，可以在 `mbTiltShiftOpen && mTiltShiftBlurValue > 0`
   时**同时移除 `aps_algo_hybridraw`**，把链逼回 NV12 路径。
   风险：决策侧给的是 HybridRaw 的流，算法被摘掉后流对不上可能拍不出图 —— 必须先在
   `docs/MODULE.md` 的「移轴模式」一节所述的四份决策配置上确认流格式，再动这个钩子。

---

## 5. 复现与验证命令

```bash
# 特性标志（service.sh 会做，手动验证用）
PREF=/data/user/0/com.oplus.camera/shared_prefs/override_config_data.xml
adb shell "su -c 'grep tilt.shift $PREF'"        # 应有 ...tilt.shift.photo.support">1

# 模式库
adb shell "su -c 'grep -ac tiltShift /data/user/0/com.oplus.camera/databases/mode_data.db'"

# 决策文件（模块服务的那份）
D=/data/user/0/com.oplus.camera/files/pop_port/oplus_camera_preview_decision_config.json
adb shell "su -c 'grep -c tilt_shift_type $D'"

# 拍照后看算法清单与是否走 HybridRaw
adb logcat -d | grep -a "tilt-shift capture algorithm added"
adb logcat -d | grep -ac hybridraw          # 移轴照理想上应为 0
```

改完 `service.sh` 需要**重装模块 zip**（或手动改 `override_config_data.xml` + 删 `mode_data.db`）才生效；
只装 APK 只影响 Java 钩子。

---

## 6. 遗留

- `docs/MODULE.md`「移轴模式」一节里「`PREREQUISITES_TILT_SHIFT_MFNR` 紧跟 `PREREQUISITES_PRIVACY_NOLINT`」
  只对 X9U 成立，X8U 是插在 `PREREQUISITES_VIDEO` 之后。
- 该节写的 `paramsHolder->tiltshift_open` 是错的，真实字段是 `tilt_shift_type`（已改）。
- 决策树那段（第 4 节）最终证明不是卡点：清单确实变成了 `ALGO_MFNR` 六项、`hybridraw` 也真的消失了，
  但成片仍然没有模糊 —— 原因见第 7 节。

---

## 7. 真正的卡点：这台机器没有 `libCaptureBokeh.so`（2026-12-03 晚）

反汇编 `libAlgoInterface.so`（原厂 md5 `b8c87733…`）得到移轴那组符号的真实地址：

| 符号 | 地址 | 作用 |
|---|---|---|
| `tiltSiftLoadLib` | `0x1b7aa38` | dlopen + dlsym，结果写进 `gTiltShiftLib` |
| `tiltShiftRegister` | `0x1b7b1a8` | `malloc(0x18)` 清零 → 调 `tiltSiftLoadLib`，`-1` 即失败 |
| `tiltShiftProcess` | `0x1b7c2fc` | 组参数 → 调 `gTiltShiftLib->TiltShiftBokeh(params)` |
| `tiltShiftUnregister` | `0x1b7b994` | 释放 |
| `getPreviewParams` | `0x1b7bd10` | 读 `tilt_shift_center_position` / `rotate_angle` / `clear_distance` |

`tiltSiftLoadLib` 在 `0x1b7ab90` 起的流程一目了然：

```
ldr x8, [x22, #0xdc8]        ; gTiltShiftLib
dlopen("libCaptureBokeh.so", RTLD_NOW|RTLD_GLOBAL)
dlsym(lib, "GetCaptureBokehVersion") -> [obj+8]
dlsym(lib, "TiltShiftBokeh")         -> [obj+0x10]
str  lib, [obj+0]                    ; 三个都成功才算加载完成
```

设备实测：

```
# ls -l /odm/lib64/libCaptureBokeh.so
ls: /odm/lib64/libCaptureBokeh.so: No such file or directory
```

库里的字符串还给出另一个候选名 `libSTDualCamCaptureBokeh.so`（`0x23e94e`），本机同样没有。
`libBokehPre.so` 是**取景**那一半（导出 `GLBokehPre`、`tiltShiftPreview_*`），
没有 `TiltShiftBokeh`、也没有 `GetCaptureBokehVersion`，替不了。

于是现象全部对上：

| 状态 | 现象 |
|---|---|
| 原厂 | `gTiltShiftLib` 为 NULL → `tiltShiftProcess+884` 的 `ldr x8,[x9,#0x10]` 解引用 NULL → SIGSEGV（`tombstone_21`，`fault addr 0x10`） |
| 加了跳板 `tilt_x8u.S`（先调 `tiltShiftRegister`） | 不再崩溃（register 返回 `-1` 就直接返回），但句柄 `base+0x3b6bdc8` 仍是 0，日志里没有一条 `tiltShiftProcess E` —— 即**节点执行了、实现没有** |

所以移轴的成片模糊不是配置问题，是这台机器的 ODM 根本没带那个库 —— 补库这条路已经走通，见第 9 节。

## 8. 成片后处理（2026-12-03 晚，**已被否决**）

既然引擎那一半不存在，就把模糊做在**已经落盘的照片**上（2026-12-03，模块 3.1.92/618）。

| 文件 | 职责 |
|---|---|
| `hook/tilt/TiltShiftBlur.java` | 纯图像算法：清晰带 + 四趟盒滤波 + 双线性混合 |
| `hook/tilt/TiltShiftGeometry.java` | 从 `TexturePreviewRequest` 拿取景用的移轴参数（中心、半径、角度、档位） |
| `hook/tilt/TiltShiftSave.java` | 监听保存队列，等文件完整后重写，并看住它以防相机再写一遍 |
| `hook/common/JpegFile.java` | 从 `FillLightBake` 抽出的 JPEG 容器处理（APPn 拼接、MPF 偏移、尾部帧） |

链路：

1. `in.k.a(CameraPicture)`（`FillLightSave` 用的同一个点）里筛 `o == "tiltShift"`；
2. 把 `.pending-xxx-IMG….jpg` 换成最终文件名，交给单线程 worker；
3. 等文件出现、大小稳定、且 `JpegFile.complete()` 说它已经完整（MPF/XMP 里承诺的尾部帧都在）；
4. 解码成可变 `Bitmap` → `TiltShiftBlur.apply` → q97 重编码 → `JpegFile.keepEverything` → `verify` → 写回 → MediaScanner 重扫；
5. 之后 2 分钟内每 2 秒看一眼大小，被相机覆盖就重做一次（最多 2 次）—— 相机可能先落一张 draft、几十秒后再写全尺寸。

算法：清晰带是以 `centre` 为心、垂直于 `angle` 的条带，`half` 内不动，`half..half+feather`
之间从 0 平滑升到 1（`u²(3-2u)` 再开方压一下，避免过渡区残留"重影"）。量都以**短边**为单位，
所以 3:4 与 9:16 看起来一致。模糊在**半分辨率**副本上做（四趟盒滤波，O(1)/像素），
再对每个像素做双线性采样回全分辨率混合 —— 这样只需要两个 int[]，16 MP 峰值约 100 MB。
实测桌面 JVM 12.6 MP 约 0.6 s，手机上预计 1.5–3 s（保存后台线程，不影响快门）。

开关与调试：

```bash
# 关掉（默认开）
setprop persist.omnicam.tiltshift.blur 0

# 覆盖几何：cx,cy,half,feather,angle(度),strength（都是短边比例，中心是 0..1）
setprop persist.omnicam.tiltshift.geo "0.5,0.45,0.10,0.14,0,1.0"

# 留一份未处理的原图到 /sdcard/DCIM/omnicam_tilt
setprop persist.omnicam.tiltdebug 1
```

日志（`persist.omnicam.tillog` 不必开，这几条恒定输出，标签 `TiltShift`）：

```
TiltShift: preview tilt params …centre 0.5,0.5 radius 0.208 degree … rotation …
TiltShift: band centre 0.500,0.500 half 0.100 feather 0.140 angle 0° strength 1.000 (preview)
TiltShift: blur 3072x4096 … radius 17px on half layer, 3481/4096 rows in 605 ms
TiltShift: band written to IMG2026….jpg 3354181 B
```

**取景参数的换算仍是猜的**：`mCurrentTiltShiftRadius` 取景日志里报 `0.208333`，
按短边当半高就是画面的 31%，比取景看着的清晰带还宽，所以代码里钳到 0.14；
`degree` 与 `rotation` 在取景空间里差了四分之一圈（`radians:-4.712389`），
角度先不跟随（保持水平带），需要时用 `tiltshift.geo` 覆盖。
下次上机第一件事是看 `preview tilt params` 那行，把真实单位确定下来。

### 8.1 离线验证

- `JpegFile` 用真实相机照（5.2 MB、带 6 个元数据段与 470 KB 尾部帧）跑过：
  拼接后 3.35 MB、`framesSane`/`complete` 仍为真、Pillow 解码像素与原图逐位相同、EXIF Make/Model 保留。
- `TiltShiftBlur` 用 stub `android.graphics.Bitmap` 在 JVM 上跑真图（`work/tilt/jvm2`），
  与 Python 参考实现（`work/tilt/proto.py`）对比：按行统计的差异曲线形状一致，
  1:1 裁切无硬边、无重影。

---

## 9. 补库 + 花屏（2026-12-03 21:3x）

### 9.1 `libCaptureBokeh.so` 已经从 X9U odm 里取出来了 ✓

X9U 的 `odm`（`payload.bin` 解出的 4.26 GB erofs 镜像）里**确实有**这个库，只是 erofs 的紧凑
索引折腾了很久（最终口径见 `.workbuddy/memory/2026-12-03.md`）。

- 落盘：`module/payload/lib64/libCaptureBokeh.so`
- 大小 **1,270,312** B（与 erofs inode `i_size` 一致），md5 `ca48f39c6fe096c8456f9b371199187f`
- ELF64 aarch64，25 段，`e_shoff + 25×64` 正好到文件尾；`.dynsym` 1769 条、1758 个导出函数
- 关键符号：`TiltShiftBokeh` @0x828e8 (3184 B)、`GetCaptureBokehVersion` @0x81f38、
  `SetTiltShiftDefaultParameters`、`GetTiltShiftParametersFromFile`、`ParseProcessingParamsjson`，
  以及整个 `OBokehSpace::CoppoBokeh`
- `NEEDED` 只有 `libc++_shared / liblog / libz / libc / libm / libdl` —— X8U 的 `/odm/lib64` 全有

### 9.2 但节点仍然没有被执行 ✗

把库挂到 `/odm/lib64/libCaptureBokeh.so`（标签 `same_process_hal_file`）之后，
在移轴模式拍了两张，`/proc/<com.oplus.camera>/maps` 里 **`capturebokeh` 命中数 = 0** ——
`tiltSiftLoadLib` 根本没被调用。

| 判据 | 无库 | 有库 |
|---|---|---|
| app 进程 maps 含 `libCaptureBokeh.so` | 0 | **0** |
| 成片清晰带 vs 上下带（平均梯度） | top 1.32 / mid 1.65 / bot 1.26 | top 1.23 / mid 1.64 / bot 1.31 |

两列几乎一样 → 模糊一点没加，库也没加载。也就是说 `aps_algo_tilt_shift` 只出现在拍照算法**清单**里
（`TiltShiftCapture` 塞进去的），引擎并没有把这一节点执行起来 —— 和第 4 节「决策文件不影响拍照决策」
是同一个墙。**补库不是瓶颈，节点执行才是。**

> 注意：`tiltSiftLoadLib` 的结果会在进程内缓存（`gTShiftLib`），所以挂库**之后必须重启相机进程**
> 再测，否则看到的仍是旧的失败结果。

### 9.3 花屏：真正的根因与修法 ✓

补库前后都会花屏，所以它跟库无关。成片像素统计给出铁证：

| 照片 | 主色 | 全图均值 RGB |
|---|---|---|
| 花屏（hybridraw 链） | `(99,122,0)` | 153 / 151 / 64 |
| 正常（mfnr 链） | 白 | 126 / 129 / 124 |

`(99,122,0)` = **R 取亮度、G/B 取色度**，即 NV21 的三平面被当成 RGB 直接编码 —— 典型的花屏。

原因：`TiltShiftCapture` 无条件把 `aps_algo_tilt_shift` 插到清单里，而原清单第一位是
`aps_algo_hybridraw`（10-bit）。节点拿到 10-bit 缓冲处理不了，输出缓冲没有回到可编码的 RGB，
JPEG 端就按 RGB 读了三平面。

修法：钩子自带 `persist.omnicam.tiltfix=mfnr`，会把 `aps_algo_hybridraw` 与
`aps_algo_fb_hdr_convert` 从清单里摘掉，走 8-bit NV12 —— 也正是 `tiltShiftProcess` 只接受的
格式（格式码 0x11 / 0x23）。`module/service.sh` 现在在 PKJ110 上首次启动就把这个属性种上：

```sh
if [ "$PROFILE" = PKJ110 ] && [ -z "$(getprop persist.omnicam.tiltfix 2>/dev/null)" ]; then
    setprop persist.omnicam.tiltfix mfnr
fi
```

实测：`IMG20261203213959` / `214227` 两张（3244×5132）颜色与结构全部正常，不再花屏。

代价：移轴模式不再走 HybridRaw/HDR 合成，暗光宽容度会差一些；换来的是能出正常照片。

### 9.4 临时把库挂进 `/odm/lib64` 的方法（不重启、不改包）

`/odm` 是只读 erofs，目标文件名不存在时 `mount --bind` 无从下手；`/odm/lib64` 本身又是
mountify 建的一层 overlay，**再叠一层会撞内核上限**：

```
overlayfs: maximum fs stacking depth exceeded
```

可行做法是绕开那一层、用底下的原始 erofs 重建：

```sh
mount -t erofs -o ro /dev/block/dm-26 /mnt/omnicam_ovl/raw          # 原始 /odm
mount -t tmpfs -o size=16m tmpfs /mnt/omnicam_ovl/wsp               # 暂存，1.3 MB 足够
#   /mnt/omnicam_ovl/wsp/odm/lib64/libCaptureBokeh.so，chcon same_process_hal_file
mount -t overlay overlay -o ro,lowerdir=/mnt/omnicam_ovl/wsp/odm/lib64:/mnt/omnicam_ovl/raw/lib64 /odm/lib64
mount -t overlay overlay -o ro,lowerdir=/mnt/opex/ovl_update_6195@2/odm/lib64/hw:/mnt/omnicam_ovl/raw/lib64/hw /odm/lib64/hw
```

新 overlay 会遮住原来那四个文件绑定（`libAlgoInterface` / `libBasicTonePhoto` / `libmsnativefilter` /
`liboplusvibratoreffect`），必须按原样 `mount --bind` 回去，否则相机会读到原厂库。
现成脚本：`work/tilt_ovl.sh on|off|st`（`off` 把两层 overlay 卸掉即回到原状，可反复切换）。

`upperdir` 千万别放 `/data`：f2fs 开了 casefold，overlayfs 会拒绝
（`case-insensitive capable filesystem ... not supported`），必须用 tmpfs。

### 9.5 下一步

要让原生 bokeh 真正出图，得先让引擎**执行** `aps_algo_tilt_shift`，而不是只把它写进清单。
第 4 节列的三条路仍然有效，其中「钩子改算法清单」已经证明只能改清单、改不了执行。
下一步应该从 `ApsProcessor` 往上一层找：谁把清单变成实际 node（`mbTiltShiftOpen` 之外还有哪个
决策结果控制节点构建），以及 X9U 的 `aps_algo_tilt_shift` 是不是由另一份 decision 文件驱动。

---

## 10. 「谁把清单变 node」——已查到底（2026-12-03 晚）

### 10.1 完整链路（X8U `libAlgoProcess.so` = APS 框架）

| 环节 | 实体 | 地址 / 说明 |
|---|---|---|
| 名字 → 枚举 | `android::algoStringToType(std::string const&)` | `0x27e91c`，2980 B |
| 反向 | `android::funcType2String(AlgoFuncType)` | `0x28499c` |
| 建 pipeline | `pipeline::PipelineConstructor(std::vector<std::string> const&, AlgoProcessData*)` | `0x5c5028` |
| 取单元列表 | `PipelineConstructor::getAlgoUnitSpListBySubAlgoName` | 被 `libAlgoInterface` 导入 |
| **查创建器** | `pipeline::FuncContainer::getFuncCreator(std::string const&, std::string const&)` | **`0x5d50c0`** |
| 全局注册表 | `pipeline::FuncContainer::sAlgoUnitMap`（`std::map`，24 B） | `.bss` `0x9f7cf8` |
| 单元构造 | `pipeline::AlgoUnit(string,string,string, int(*)(AlgoProcessData*), string, int, AlgoFuncType, bool)` | `0x5d2360` / `0x5d203c` |
| 依赖登记 | `AlgoUnit::regDependency(initializer_list<string>)` | `0x5d2cf0` |
| 状态登记 | `AlgoUnitStatusMgr::addInitStatusLocked(AlgoType, SubAlgoType, fn, fn, bool)` | `0x5c3e04` |

`algoStringToType` 的 if-else 链**认识** `aps_algo_tilt_shift`（`0x27ee90` 处），
而且 `libAlgoProcess` 里有一张 `std::string` 数组按下标逐项初始化，tilt_shift 落在**索引 46**。
所以「名字解析」这一层完全没问题。

### 10.2 关键否定性结论：`tiltShiftRegister` 是死代码

`libAlgoInterface.so`（X8U 原厂 `stock.so`）里：

```
tiltShiftRegister  @0x1b7b1a8  size 2028   (导出符号，bind=GLOBAL)
tiltSiftLoadLib    @0x1b7aa38  size 1904
tiltShiftProcess   @0x1b7c2fc  size 3272
tiltShiftUnregister@0x1b7b994  size 864
```

对 `tiltShiftRegister` 做了**四种**引用检查，全部为 0：

| 检查 | 结果 |
|---|---|
| 直接 `bl` 调用 | **0** |
| `adrp + add` 取地址 | **0** |
| `.data` / `.rodata` 里的绝对指针（含重定位后） | **0**（唯一"命中"在 `.dynsym` 的 `st_value` 字段，是符号表自身） |
| 框架侧按名 `dlsym` | 不可能：`libAlgoProcess` 里 `"tiltShift"` 出现 **0** 次 |

`tiltShiftRegister` 自己的逻辑很清楚（一旦被调用必然 dlopen）：

```
gTiltShiftLib = APSMemTrace::Native::malloc(0x18)
if (!gTiltShiftLib) return
*obj = {0,0,0}
ret = tiltSiftLoadLib()          // ← 内部 dlopen("libCaptureBokeh.so", RTLD_LAZY|RTLD_NODELETE)
if (ret == -1) goto fail
```

**所以它从未被调用 → `libCaptureBokeh.so` 从未被 dlopen → 与实测 `maps` 命中 0 完全吻合。**
补库不是瓶颈，注册链才是。

### 10.3 X9U 也一样（已实证，不是 X8U 独有的裁剪）

从 X9U 的 4.26 GB `odm.img` 里把框架库也取出来了（erofs 目录遍历修好后可任意取文件）：

| | X8U | X9U |
|---|---|---|
| `libAlgoProcess.so` | 7,160,952 B | **7,275,960 B**（`nid=128251392`，压缩块 817） |
| `"tiltShift"` 字符串 | 0 | **0** |
| `"tiltShiftRegister"` | 0 | **0** |
| `"aps_algo_tilt_shift"` | 1 | 1 |
| `algoStringToType` | 2980 B | 3284 B（认识的算法名集合**相同**） |
| `InitItf` 系列 | 6 个，无 tilt | 6 个，无 tilt |

X9U 的 `libAlgoInterface.so` 里 `tiltShiftRegister` 同样：`bl`=0、`adrp+add`=0、指针=0。

> **换句话说：X9U 的移轴成片也走不到原生 bokeh。** 那个库在 X9U 上存在，
> 是因为 `libOPAlgoCamSinglePortrait` / `CaptureDualPortrait`（人像/景深）共用它，
> 不是给移轴用的。`TiltShiftBokeh` 只是这条产品线里预留但未接线的实现。

### 10.4 修正（2026-12-04）：注册链是完整的，断点在库没挂到 `/odm/lib64`

10.2 / 10.3 的结论**是错的**，错在两处工具缺陷，现已修掉：

1. `find_ptr()` 在文件里搜 8 字节绝对指针 —— 但 `R_AARCH64_ABS64` / `GLOB_DAT` 槽在磁盘上
   就是 **0**，由 linker 运行时填。所以"指针=0 条"根本不是证据。
2. `.rela.dyn` **不是**标准的 24 字节 Elf64_Rela 数组，而是
   `SHT_ANDROID_RELA`（`sh_type = 0x60000002`）的 APS2 打包格式：
   `"APS2"` + sleb128(count) + sleb128(offset) + 分组数据（组大小/组标志/按位共享的
   info、offset delta、addend delta）。按 24 字节硬解会得到垃圾（本次实测 `r_offset`
   最大值 `0xfff0808082817b90`）。正确解码后 `libAlgoProcess` 有 1218 条、恰好耗尽 section。

用 `work/aps_deep/prelocs.py` + `xref3.py` 重做后：

| 事实 | 证据 |
|---|---|
| `tiltShiftRegister` **有** 3 处动态引用 | `0x24c0888` ABS64、`0x24db400` GLOB_DAT、`0x24e9bf0` ABS64 |
| 5 个 tilt 函数连成一张指针表 | `0x24e9bf0` Register / `0x24e9bf8` Unregister / `0x24e9c08` Process / `0x24e9c18` GetInfo |
| `sAlgoUnitMap` 的容器类型 | `map<string, map<string, F>>`；节点 0x50 B = 0x20 头部 + 0x18 key + 0x18 value |
| 往里写的 API | `FuncContainer::registerFunc` @ `0x143b4d4`，**208 个调用点**，每桩固定间隔 0x54 |
| tilt_shift 注册完整 | `aps_subalgo_tilt_shift` → `tiltShiftRegister` / `tiltShiftUnregister` / `tiltShiftProcess`，调用点 `0x140e6e8` / `0x140e73c` / `0x140e790` |

> 那 208 个桩注册的 handler 指向 `0x144xxxx` 一带，**不是算法实现，是 AlgoUnit 工厂**
> （每个都是 `new(0x588)` + vtable + 声明自己的子单元）。真正的算法实现在 `0x1b7aaxx` 区：
> `tiltShiftRegister` @`0x1b7b1a8`、`tiltSiftLoadLib` @`0x1b7aa38`、
> `tiltShiftProcess` @`0x1b7c2fc`、`tiltShiftUnregister` @`0x1b7b994`。

`getFuncCreator` @`0x5d50c0` **确实是死代码，但不是"没人调"，而是它查错了表**：
它 `ldr x21,[x21,#0x618]` 拿到的是 `FuncContainer::empty`（`.bss 0x9f7d10`，恒空 map）的
GLOB_DAT 槽，遍历一个永远为空的树，未命中就走 `new(0x588)` 默认构造。
外层 key 走的 `sub_5c845c` 才是 `sAlgoUnitMap::operator[]`（`0x6bf610` → `0x9f7cf8`）。
所以 **hook `getFuncCreator` 没有意义**（路线 1 的前提不成立）。

真正的断点在库的可见性：

```
tiltSiftLoadLib:  dlopen("libCaptureBokeh.so")            ; 裸名，vit=0x136901
                  handle -> libAlgoInterface+0x3b6bdc8
tiltShiftProcess: 0x1b7c354  cbz w8, <error>               ; 句柄为 0 直接返回
```

X8U 的 `/odm/lib64` 里没有 `libCaptureBokeh.so`，而 `post-fs-data.sh` 明确写着
「The X9U algorithm libraries (`payload/algo/*`, `payload/lib64/*`) are **NOT bound** on this
profile」—— 所以把库放进 `payload/lib64/` 等于没放。**这就是"补了库、节点跑了、没有模糊"
的全部原因。**

已修：`post-fs-data.sh` PKJ110 段新增第 5 项，首次安装 `cp` 到 `/odm/lib64`（erofs 不能长文件、
`mount --bind` 要求目标已存在），之后每次启动改为 bind 覆盖。开关 `disable_native_bokeh`。

### 10.5 验证清单（设备侧）

```sh
# 1. 库是否真的可见
ls -l /odm/lib64/libCaptureBokeh.so        # 应为 1270312 B
# 2. 相机进程是否加载
grep -c CaptureBokeh /proc/$(pidof com.oplus.camera)/maps     # >= 1
# 3. 库日志
logcat -s ALGO_TILT_SHIFT                  # 应出现 tiltSiftLoadLib E，且无 " load ... fail"
# 4. 处理阶段
logcat | grep -i "tiltShiftProcess"        # 出现即表示句柄非 0、开始进算子
```

第 2 步为 0 时不要急着怀疑库：先看 `mount.log` 里是 `capture bokeh installed`（首次）
还是 `native bind ok`（后续）—— 失败会写 `capture bokeh FAIL`。

### 10.6 此前评估的三条路（已被 10.4 取代）

1. **native 注入（唯一能真正调用原生算子的路）**
   拦 `FuncContainer::getFuncCreator`（`0x5d50c0`）或 `PipelineConstructor`，
   在算法名是 `aps_algo_tilt_shift` 时返回一个 creator，其 process 回调直接指向
   `android::tiltShiftProcess(AlgoProcessData*)`（签名恰好是 `int(*)(AlgoProcessData*)`，
   和 `AlgoUnit` 构造参数完全对得上）。还要先手动调一次 `tiltShiftRegister` 让
   `gTiltShiftLib` 初始化。工程量：需要在相机进程做 inline hook + 自建 `.so`。
2. **JNI 后处理，但调原厂 `TiltShiftBokeh`**（而非 Java 重写）
   JNI 里 dlsym `TiltShiftBokeh`，按 0x38 入参结构 + `capture_bokeh_params.json`
   （`/odm/etc/camera/capture_bokeh_params.json`，626 B，字段已确认）喂 NV12/0x11/0x23。
   比 Java 实现快且效果一致，但**需要深度/mask**，取不到就只剩"纯径向模糊"。
3. **回退成片后处理**（上一轮 3.1.92/618 的方案，用户已否决）。

### 10.7 本轮新增的可用工具

```
work/x9u/erofs2.py         # erofs 目录遍历（FLAT_PLAIN / FLAT_INLINE 都正确）
work/x9u/extract_any.py    # 按 nid 提取任意压缩文件（自动处理 PLAIN 簇）
work/aps_deep/elfx.py      # ELF 段/符号/指针查询
work/aps_deep/xref.py      # adrp+add 引用扫描
work/aps_deep/xref2.py     # adrp+ldr/str 引用扫描
work/aps_deep/blref.py     # 直接 bl 调用扫描
work/aps_deep/pltmap.py    # PLT 桩 → 导入符号名
work/aps_deep/pltcall.py   # 导入函数 → 所有调用点
work/aps_deep/relocs.py    # .rela.dyn 相对重定位查询（**只对标准 Elf64_Rela 有效**）
work/aps_deep/prelocs.py   # APS2 (SHT_ANDROID_RELA) 打包重定位解码 —— 本库必须用它
work/aps_deep/xref3.py     # adrp 表 + 正确缩放 imm12 的 add/ldr/str 引用扫描
work/aps_deep/harvest_reg.py # 抽 FuncContainer::registerFunc 全部调用桩（className/func/handler）
work/x9u/libAlgoProcess_x9u.so   # X9U 框架库（7275960 B，md5 ff4ad7e226f6eded5220c7a09abba949）
```

**`xref2.py` 会漏检 `ldr`**：`imm12` 是按访问宽度缩放后编码的（`#0x618` 存成 `0xC3`），
直接拿未缩放的 `low` 比会全部落空。用 `xref3.py`。

**APS2 头是变长的**：`"APS2"` + sleb128(count) + sleb128(offset)，分组数据从
`4 + len(count) + len(offset) + offset` 开始；本库 offset=0，count=1218。
验证方式：解完后 group 流恰好耗尽 section。

**erofs 目录遍历的正确姿势**（之前一直失败的原因）：
`EROFS_INODE_FLAT_INLINE` 内联的是**尾块**不是首块 ——
数据 = `[blkaddr 起 size//4096 块] + [inode+xattr 之后的 size%4096 字节]`。
dirent 12 字节、名字不以 `\0` 结尾（长度 = 下一个 `nameoff` − 自身）。

---

## 11. 设备实测（2026-12-04，PKJ110 / X8U）

库里已经能看见、进程却没加载 —— 这轮把「为什么」追到底了，结论是**链路断在 app 侧**，不是库。

### 11.1 库确实挂进去了

`/odm/lib64` 是 mountify 建的**无 upperdir 只读 overlay**
（`lowerdir=/mnt/vendor/mountify/odm/lib64:/odm/lib64`），`cp` 报
`Read-only file system`，而 mountify 的 `lowerdir` 路径在挂载完成后已不可达
（`/mnt/vendor/mountify` 与 shell 同命名空间却不存在 —— 它是被 detach 的 tmpfs）。

可用做法（`work/tilt_ovl.sh on`，已实测）：

1. `umount /odm/lib64/hw`、`umount /odm/lib64`，用 `dm-26` 把原始 erofs 挂到 `/mnt/omnicam_ovl/raw`；
2. tmpfs 里放 `libCaptureBokeh.so`，`lowerdir=wsp/odm/lib64:raw/lib64` 重新 overlay 到 `/odm/lib64`；
3. 补回被遮的挂载：`/odm/lib64/hw`、`libAlgoInterface.so`、`libmsnativefilter.so`、
   `libBasicTonePhoto.so`、`liboplusvibratoreffect.so`（只有 OPlusHapticsEnhancer 一个模块在贡献 odm 文件）。

结果：`files=363 → 364`，三个关键绑定 md5 与之前完全一致，相机正常出图。
所以 **post-fs-data.sh 里那句 `cp` 在真机上是失败的**（ro），首次安装那条分支要改成
「先 umount + 重建 overlay」或改用 mountify 的 `system/` 聚合布局。

### 11.2 但没有任何进程打开它

`grep -c CaptureBokeh /proc/<pid>/map_files`：

| 进程 | 结果 |
|---|---|
| `cameraserver`（8544） | 0（但它有 3 个 libAlgoInterface 映射） |
| `com.oplus.camera`（11054） | 0（同样有 libAlgoInterface + libAlgoProcess） |

日志里也**一句 `tiltShiftProcess E` 都没有**（这些字符串在库里都有：
`tiltShiftProcess E` / `tiltShiftProcess ret: %d` / `gTiltShiftLib is null!` / `tiltSiftLoadLib E`）。
→ 节点从头到尾没被创建。

### 11.3 关键：app 从来没把移轴告诉引擎

打开 `persist.camera.aps.core.debugMask=0xffffffff` 后成片日志暴露了真相：

```
APSCaptureAlgoTriggerDecision.cpp:656  addCaptureAlgoTriggerModeIfNeed()  captureAlgoTriggerMode is nullptr!
APSCaptureAlgoTriggerDecision.cpp:868  getAllPipelineNodes()  captureAlgoTriggerMode is nullptr!
```

- 该 null **只在移轴 + `tiltfix=mfnr` 时出现**：普通拍照 0 次、移轴且保留 hybridraw 0 次。
  也就是说 **`tiltfix=mfnr` 摘掉 `aps_algo_hybridraw` 会让整个成片 APS 管线变成空的**
  （对照日志：保留 hybridraw 时 `ALGO_HYBRIDRAW` 跑了 102 行、`ALGO_CAPTUREDECISION` 12 行；
  摘掉之后这两个都没了）。之前「mfnr 不花屏」的另一半原因就是这个 —— 它顺手把管线也关了。
- 即使管线正常（保留 hybridraw），日志里仍然没有 `APS_LOGALGO_TILT_SHIFT`，
  `ALGO_*` 只出现 `HYBRIDRAW / CAPTUREDECISION / UPSCALE / COUPLEHDR / OPLUS_SEGMENT`。
- `ApsAdapter` 的整条 `newParameters` 参数流里 **`tilt` 相关键一个都没有**。

引擎侧不是没实现：`ApsPreviewDecision::appAlgoflagDecision(vector<string>&)`
（`0x1e9a094`，7756 B）会读 meta 键 `tiltshift_open`（`0x12e85e`）、`blur_value`（`0x2204eb`），
命中就往 flag 向量里塞 id（`0x36`/`0x2f`/`0x38`）。
app 里也有对应常量 `CameraParameter.PreviewKey.TILT_SHIFT_ENABLE / TILT_SHIFT_PARAM`、
`KEY_TILT_SHIFT_TYPE`。**但这些键在 X8U 的 app 里没有任何一处往 APS meta 里写。**

### 11.4 预览是真的有模糊，成片没有

量化（Laplacian 均值，预览 1080×2376 三带）：

| 截图 | 上 | 中 | 下 |
|---|---|---|---|
| 普通拍照 | 4.92 | 5.70 | 5.94 |
| 移轴预览 | **2.10** | **8.09** | **2.18** |

预览的移轴是 app 自带 GL 实现的（`libApsTiltShifPreviewJni.so` + `libTiltShiftPre.so`，
日志 tag `TiltShift:`，`previewTiltShift_process` / `processTextureByMask_TiltShift`），
**和 `libCaptureBokeh.so` 无关**。成片（3244×5132）三带 1.55 / 2.40 / 2.90，没有带状差异。

### 11.5 结论

X8U 的「移轴」是**只做了预览、没做成的功能**：
预览走 app GL，成片本该走 APS `aps_algo_tilt_shift` → `tiltShiftProcess` → `libCaptureBokeh.so`，
但 app 从来没有把 `tiltshift_open` 等参数传给引擎，决策侧因此永远选不出移轴管线。
补库只是必要条件，不是充分条件 —— 库在、路径对、句柄也会被填，**但没人叫它**。

剩下唯一没试的杠杆：在 `TiltShiftCapture` 钩子里除了算法清单，再把
`tiltshift_open` / `blur_value`（以及 `KEY_TILT_SHIFT_TYPE` 等）写进 meta，
看 `appAlgoflagDecision` 是否因此产出 tilt flag、日志是否出现 `APS_LOGALGO_TILT_SHIFT`。
成本是一次重编 APK；经验上还要解决 hybridraw 的 10bit 花屏（§9.2）才有可用的成片。

---

## 12. 试过了：注入参数点不亮（2026-12-04 08:00-08:15）

§11.5 留下的那个杠杆已经做完，**结果是负的**，而且这次能说清为什么。

### 12.1 Java 侧的两套参数，不是一套

| 场景 | 对象 | 结构 |
|---|---|---|
| capture 决定 | `ApsProcessor.createMetaItemInfo(CameraRequestTag)` → `ImageCategory$MetaItemInfo` | 继承 `ApsParameters$ParameterModel`，内部 `Map<ApsParameters$Key, Object>`，键 99 个 |
| 送进 native 的参数 | `APSClient.addFrameBuff(ApsCaptureParam, String[], String[], ApsWatermarkParam)` | 第二参 `String[386]` 是 key/value 交错表，第三参 `String[6]` 是算法清单 |

`ApsParameters$Key` 的构造器是 `(String name, int category)` / `(String name, int category, Object default)`，
`equals/hashCode` 都实现了，`ParameterModel` 提供 `setParameter(Key, Object)`。

把 `tiltshift_open=true` / `blur_value=70` 写进 capture meta **成功**
（日志 `meta tiltshift_open = true via setParameter(Key)`），
但 `addFrameBuff` 收到的 `String[386]` 里**没有**这两个键，也没有 `capture_algo_list` —— **两者是两份独立的数据**。

### 12.2 改 addFrameBuff 也到不了执行层

直接在 `addFrameBuff` 的 before 里追加（日志 `addFrameBuff pairs 386 -> 388`）并把
`aps_algo_tilt_shift` 插进 `String[6]` 清单，引擎依然一句 `APS_LOGALGO_TILT_SHIFT` 都没有。

`previewDecision(ApsPreviewDecisionParam)` 在整轮拍摄里**一次都没被调用**，
所以 `ApsPreviewDecision::appAlgoflagDecision` 那条（读 `tiltshift_open` / `blur_value`）在 X8U 的拍照链上根本没跑。

### 12.3 真正的墙在 trigger 决策

打开 `persist.camera.aps.core.debugMask=0xffffffff` 后：

```
APSCaptureAlgoTriggerDecision.cpp:868  getAllPipelineNodes()  captureAlgoTriggerMode is nullptr!
```

- `APSCaptureAlgoTriggerDecision` 只有**两个**子模式：`ApsCaptureAlgoTriggerTr`（↔`APS_ALGO_TURBO_HDR`）、
  `ApsCaptureAlgoTriggerHr`（↔`APS_ALGO_HYBRIDRAW`），由 `sCapDecisionMode` 静态表绑死。
- `updatePipelines()`（`ApsCaptureDecision24019.cpp`）按模式增删 pipeline，日志里的名字只有
  `pfV1Init / pfV1Process / pfV1Uninit / portraitrepair*` 等，**没有任何 tilt pipeline**。
- `libAlgoProcess.so`（APS 框架，7,160,952 B）里 tilt 相关字符串总共 **3 条**：
  `TILTSHIFT`、`aps_algo_tilt_shift`、`aps_subalgo_tilt_shift` —— 只是名字。
  真正的实现（`tiltShiftProcess` / `TiltShiftBokeh` / `gTiltShiftLib` / `APS_LOGALGO_TILT_SHIFT`）
  全在 `libAlgoInterface.so`。

也就是说：`tilt_shift` 在框架里**没有对应的 capture pipeline 位置**，算法清单里写它也不会建节点。
`tiltfix=mfnr` 摘掉 hybridraw 后连 Hr 模式都不成立，`captureAlgoTriggerMode` 直接为空、整条链被跳过
（这也是它"不花屏"的另一半原因）。清空 tiltfix 恢复 hybridraw，本张实测又花屏（均值 155/150/62）。

### 12.4 结论

X8U 的移轴 = **app 侧 GL 预览有、APS 成片没有，而且 APS 侧没有可挂载的位置**。
不是参数没传（传了也没用），不是库没挂（挂了也没人调），而是 trigger 决策表里根本没有这条 pipeline。
X9U 同理（两版 `libAlgoProcess.so` 的 tilt 字符串集合一致）。

补库这条路到此为止可以收尾：`libCaptureBokeh.so` 与 `tiltShiftProcess` 在 X8U 上是**没有调用者的死代码**，
`tiltfix=mfnr` 保持默认即可（它同时也是防花屏开关）。

## 13. 对照 MUSE-X8U-V4-test245：他的成片也没有移轴（2026-12-04 08:14-08:56）

工作区根目录的 `MUSE-X8U-V4-test245-KSU.zip`（作者「苯宝宝是个醛」，二改移植「在日出之前」，
模块 id `omnicam_muse_x8u`，APK `MUSE-X8U-V2.apk`）里，移轴只由 **一个类、两处钩子** 实现：
`local.jiege.hook.opus221.TiltShiftCapture216`，由 `Opus221Entry.installCameraEarlyHooks` 在
`com.oplus.camera` 里无条件 `install()`。

### 13.1 他的两处钩子

| 钩子 | 目标 | 动作 |
|---|---|---|
| `hookUseCase` | `com.oplus.ocs.camera.producer.mode.PhotoMode.getSurfaceUseCase(String,boolean,Float)` | `afterHookedMethod`，`thisObject instanceof TiltShiftPhotoMode` 时把 `sat_photo_none_yuv_case` → `sat_photo_case`、`sat_photo_none_yuv_full_size_case` → `sat_photo_full_size_case` |
| `hookCaptureList` | `com.oplus.ocs.camera.consumer.ApsProcessor.createMetaItemInfo(CameraRequestTag)` | 读 `CameraRequestTag.mbTiltShiftOpen` / `mTiltShiftBlurValue`，为 true 时取 `ParameterKeys.KEY_CAPTURE_ALGO_LIST`，在 `aps_algo_rotate_mirror` 之前插入 `aps_algo_tilt_shift`，再 `setParameter` 写回 |

两处都**没有**走 Symbols 表，是硬编码类名；但类确实存在 —— 不在相机 APK 里，而在
**`/product/framework/com.oplus.camera.unit.sdk.jar`**（dex-in-jar，5,353,759 B）。相机进程的
`/proc/<pid>/maps` 里能看到它。所以「相机 APK 里搜不到 `producer/mode`」是假阴性，别据此下结论。

他**没有**给 X8U 换任何与 tilt 相关的原生库或配置：
- `x8u-fix.sh` 只 bind `/odm/lib64/libmsnativefilter.so`（滤镜渲染器）；PKU110 profile 里 `BIND_ISP=0`、`BIND_GAMMA=0`；
- `profiles/PKU110/config/camera_unit_config` 的 `tilt_shift_mode` 7 条与原生完全一致；
- `profiles/PKU110/config/oplus_camera_preview_decision_config.json`（378,734 B，明文替换原厂 360,920 B 的加密版）**没有 tilt 节点**；
- `aps_algo_tilt_shift` 在原生 `oplus_camera_algo_switch_config` 里本来就是 1（3 处），不是他改的；
- 唯一带 `com.oplus.feature.tilt.shift.photo.support=1` 的是 `payload/oplus_camera_config`，
  那是**非 X8U profile** 用的文件，PKU110 profile 的 `oplus_camera_config`（82,175 B）里没有这条。

### 13.2 本机实测：两处钩子一处空转、一处被吞

把 `persist.omnicam.tillog=1`、`persist.omnicam.tiltshift.blur=0`（关掉我们自己的成片后处理）、
`tiltfix=off`（保留 hybridraw）后进移轴拍一张，logcat 里（我们的实现与 Muse 等价）：

```
TiltShift: use case kept sat_photo_case          <- 原生已经是 yuv case，Muse 的改写永远不触发
TiltShift: tilt-shift capture blur 70 fix off 6 -> [aps_algo_hybridraw, aps_algo_oplus_segment,
           aps_algo_fb_hdr_convert, aps_algo_tilt_shift, aps_algo_rotate_mirror,
           aps_algo_upscale, aps_algo_watermark]
```

- **lever A（use case）**：本机原生就返回 `sat_photo_case`，`sat_photo_none_yuv_case` 一次都没出现 →
  Muse 的 `setResult` 是空操作。
- **lever B（算法清单）**：原生清单 6 条里**没有** `aps_algo_tilt_shift`，插入确实生效（6→7），
  和 Muse 完全一样的插入位置（`rotate_mirror` 之前）。但引擎收到后仍然不建 tilt 节点 → 成片无带状虚化。
  这正是 §12 的结论，Muse 用的就是同一个口子。

### 13.3 成片实测

同一机位、同一模式，只改 `tiltfix`：

| 文件（work/muse245/evidence/） | tiltfix | 结果 |
|---|---|---|
| `x8u-tilt-fixoff-sharp.jpg` | off | 色彩正常、全幅清晰（3244×5132） |
| `x8u-tilt-fix-tone-sharp.jpg` | tone | 色彩正常、全幅清晰 |
| `x8u-tilt-fixoff-falsecolor.jpg` | off | **花屏**（绿/橙假色）；9 带 Laplacian 呈强中带（18.2）两侧极低（1.0-2.5），形似移轴但不可复现，第二次同样配置就正常了 |

降采样后 9 带清晰度（顶→底）：

- `fixoff-sharp`  9.68 / 6.83 / 6.55 / 7.47 / 11.33 / 13.96 / 7.10 / 5.27 / 6.14 —— 与普通照片同形
- `tone`          9.73 / 6.99 / 6.56 / 7.51 / 11.47 / 13.99 / 7.14 / 5.27 / 6.14 —— 同形
- `fixoff 花屏`   2.17 / 1.02 / 2.51 / 6.10 / 18.23 / 5.02 / 1.49 / 3.99 / 6.14 —— 中带尖峰两侧塌陷

即：**没有带状虚化**。那张花屏图的"中带清晰、两侧糊"是花屏本身的产物，不是移轴；同配置重拍即消失。

### 13.4 结论

- Muse test245 在 X8U 上的移轴成片**同样没有效果**，且他的手段与本仓库 §12 的实现等价（我们还多一个
  `tiltmeta` 直写 meta 的开关，他连这个都没有）。
- 他自己的变更日志 `assets/OPUS120-FIXES.txt` 第 1 行写着「移轴暂缓」（test116），与实测一致。
- 也就是说：**没有任何现成模块解决了 X8U 的移轴成片**，问题不在 Java 侧参数，而在
  `libAlgoProcess.so` 的 trigger 决策表 + `libCaptureBokeh.so` 缺失（§7、§12）。
- 想再往下走，只剩 §8 那条（app 侧 GL 后处理，`TiltShiftSave` 已实现，`persist.omnicam.tiltshift.blur`
  控制，默认 1=开）—— 这条路是唯一能在成片上得到与预览一致带状虚化的办法，但用户此前否决过
  「成片后处理」，重启这条路需要用户点头。

## 14. 复核：成片移轴不是"没有实现"，是原厂成片本身花屏（2026-12-04 09:00-09:40）

§11-§13 的结论建立在两个前提上，两个都被这次复核推翻了。

### 14.1 前提一错了：app 侧的清单和参数一直是完整的

`ApsProcessor.getAlgoFromApp(CameraRequestTag, ApsCaptureResult)`（SDK dex `0x2346c2..0x2346d2`）：

```
0187: iget-boolean v10, tag.mbTiltShiftOpen
0189: if-eqz v10, 0192
018b: iget v10, tag.mTiltShiftBlurValue
018d: if-lez v10, 0192
018f: ArrayList.add("aps_algo_tilt_shift")
```

真机实测（`persist.omnicam.tiltalgo=dump`，移轴模式拍一张）：

```
getAlgoFromApp mbTiltShiftOpen=true mTiltShiftBlurValue=70 mTiltShiftType=1
  mTiltShiftCenterPosition=[0.0, 0.0] mTiltShiftClearDistance=400.0
  mTiltShiftRotateAngle=90.0 mTiltShiftPreviewSize=[1920, 1440]
  list=[aps_algo_face_rectify, aps_algo_tilt_shift, aps_algo_rotate_mirror,
        aps_algo_upscale, aps_algo_face_restore, aps_algo_watermark]
```

**清单里有 tilt，7 个 tilt 字段齐全。** 之前"原生清单 6 条无 tilt"读的是
`createMetaItemInfo(tag)` 里 meta 的 `KEY_CAPTURE_ALGO_LIST` —— 那是**另一份**清单
（`[hybridraw, oplus_segment, fb_hdr_convert, rotate_mirror, upscale, watermark]`），
不是 APS 真正拿到的那份。§12 的"三处注入被吞"因此是在错误的对象上做的实验。

### 14.2 前提二错了：feature flag 不是成片开关

`DefaultUtil.setDefaultVendorTagConfigure`（SDK dex `0x26ea6e`）把
`com.oplus.feature.tilt.shift.photo.support` 和 `...fastvideo.support` 的默认值写成 `"0"`，
而 X8U 的 `/odm/etc/camera/config/oplus_camera_config`（70,840 B，md5 `1256933c…`）里两项都没有。
但这个 flag 只在 `FilterProcessUnitSDK.toGalleryList` 里用来决定是否加入
`sTiltShiftFilterGroup`（移轴滤镜组），成片节点不看它 —— 清单照常带 tilt。

### 14.3 花屏归因：六个对照

同一机位、移轴模式、`persist.omnicam.tiltfix=off`（保留 hybridraw）：

| # | 配置 | 结果 |
|---|---|---|
| 1 | 默认（有 bokeh 库、有 tilt 节点） | **花屏**（绿/橙假色，4.0 MB） |
| 2 | 移除 `libCaptureBokeh.so`（重挂 overlay） | **花屏** |
| 3 | `tiltalgo=remove`：从两份清单都拿掉 tilt 节点 | **花屏** |
| 4 | `tiltclear=1`：清掉 tag 的 `mbTiltShiftOpen`/`mTiltShiftBlurValue` | **偏色**（均值 RGB 150.7/150.9/**63.7**，缺蓝） |
| 5 | `tiltdown=1`：`mbOutputSizeDownScaleEnable` 改回 true | **几乎纯橙**，尺寸降到 1620×2564 |
| 6 | 非移轴（哈苏超清）+ 同样 `tiltfix=off` | **正常**（9.66/7.53/13.95/8.83/13.29/12.36/6.43/5.65/6.02） |
| 7 | 移轴 + **模块 hook 全关**（`camera_unit_feature_config.protobuf` 解绑，`UnmountedGuard` 判定 features off，水印变成 "OPPO Find X8 Ultra"） | **花屏**（均值 RGB 150.6/151.0/**63.7**） |

第 7 行是关键：**近似原厂的状态下，移轴成片一样花屏。**

### 14.4 结论修正

- X8U 的移轴**不是没有成片实现**：app 侧参数与清单完整，引擎也建了节点。
  坏的是**移轴模式在这个固件上的成片渲染本身** —— 输出是绿/橙假色，典型的缓冲区格式
  （位深或平面布局）解析错误，与 tilt 节点、`libCaptureBokeh.so`、tilt 参数、我们的模块都无关。
- `tiltfix=mfnr` 之所以"不花屏"，是因为摘掉 `aps_algo_hybridraw` + `aps_algo_fb_hdr_convert`
  后 `captureAlgoTriggerMode` 为空、整条成片 APS 管线被跳过 —— 代价是任何 APS 效果都没有。
- 移轴模式与普通拍照在成片侧只剩两处差别：`TiltShiftPhotoMode.updateOutputSizeWithDecision`
  把 `mbOutputSizeDownScaleEnable` 强制 false（试 true 更糟），以及 `mPictureSize=4096x3072`。
  要继续往下查，方向是这两个，而不是算法清单或参数。
- 因此"补库"这条路彻底不用再想；想让成片有可用的移轴，仍然只有 app 侧 GL 后处理
  （`TiltShiftSave`，`persist.omnicam.tiltshift.blur`）。

### 14.5 本轮新增的实验开关（默认全关，保留供换固件复核）

| 属性 | 作用 |
|---|---|
| `persist.omnicam.tiltalgo` | `dump` 打印 `getAlgoFromApp`/`createMetaItemInfo` 的清单与 tag 的 tilt 字段；`remove` 拿掉 tilt 节点；`first`/`last` 把它移到清单首/尾；其他值确保它在 |
| `persist.omnicam.tiltflag` | 非空时让 `ApsUtils.getVendorTagConfig` 对 `com.oplus.feature.tilt.shift.*` 回答 `1` |
| `persist.omnicam.tiltdown` | 非空时把 `mbOutputSizeDownScaleEnable` 改回 true |
| `persist.omnicam.tiltclear` | 非空时在 APS 看到 tag 之前清掉 `mbTiltShiftOpen`/`mTiltShiftBlurValue` |

### 14.6 设备状态

实验全部结束已复原：`tilt_ovl.sh on`（bokeh 库在，364 文件，三个库 md5 与实验前一致）、
`apply-now.sh` 指纹全部 ok、属性回到 `tiltfix=mfnr` + `tiltshift.blur=1`、其余实验属性已删。
恢复后拍一张确认正常（均值 RGB 125.8/128.7/123.7）。
证据图：`work/tilt_native.jpg`（花屏）、`work/tilt_nobokeh.jpg`、`work/tilt_removed.jpg`、
`work/tilt_clear.jpg`、`work/tilt_down.jpg`、`work/ctrl_hassel.jpg`（正常对照）、`work/tilt_stock.jpg`（模块关闭仍花屏）。

## 15. 定案：崩 + 无带 + 偏色，三个问题分别是什么（2026-12-06，3.2.02）

上一轮留下的结论是「成片本体在这台固件上坏掉，只能做 app 侧后处理」，但后处理那条实际上**从来没有生效过**，
而且现场还多了两件事：实验属性没清干净、以及**拍移轴会直接把相机进程 abort**。

### 15.1 现场先清掉的遗留

设备上还挂着上一轮实验的三个属性：`tiltalgo=dump`、`tiltclear=1`、`tiltdown=1`。其中 `tiltclear` 会把 tag 的
`mbTiltShiftOpen/mTiltShiftBlurValue` 清零（tilt 节点直接消失），`tiltdown` 会把输出尺寸改成普通拍照的取值。
文档 §14.6 说「已复原」，实际没有。清法：`work/natural/clear_tilt_props.sh`。

### 15.2 崩溃：`APSCaptureModeManager::endCapture` abort

一拍移轴，相机进程 SIGABRT：

```
#01 libc.so (raise+136)
#02 /odm/lib64/libAlgoProcess.so (android::APSCaptureModeManager::endCapture(void*)+13040)
#03 /odm/lib64/libAlgoProcess.so (APSCaptureManager::process(AlgoProcessData*)+2596)
#04 /odm/lib64/libAlgoProcess.so (android::APSThreadPool::doWork()+1380)
```

触发条件是 `tiltfix=mfnr`（模块在 `service.sh` 里给 PKJ110 设的默认）**加上**清单里还留着
`aps_algo_tilt_shift`：hybridraw 被摘掉、tilt 节点还在，成片 APS 管线不完整，收尾时断言失败。
摘掉 tilt 节点还不够（照样 abort）——因为管线已经被 `mfnr` 摘空。

另外 `/odm/lib64/libCaptureBokeh.so` 现在**不存在**（只有 `payload/lib64` 里那份），所以就算节点跑起来也没有实现。

### 15.3 修法：去掉 `mfnr` 默认 + 恢复降采样 + app 侧画带子

| 位置 | 新默认 | 退回 |
|---|---|---|
| `service.sh` 的 `tiltfix` | `off`（不再强制 mfnr；老值 `mfnr` 会一次性地迁移成 `off`） | 手动 `setprop … mfnr` |
| `TiltShiftCapture` 恢复 `mbOutputSizeDownScaleEnable` | 开 | `persist.omnicam.tiltclear` 无关；`persist.omnicam.tiltdown=0` 关 |
| `TiltShiftCapture` 清 tag 的 tilt 字段 | 关（保持 app 自己的请求，实验用 `tiltclear=1`） | 同上 |
| `TiltShiftSave` 在成片上画带子 | 开 | `persist.omnicam.tiltshift.blur=0` |

关键的一条是**不再把 hybridraw 从清单里摘掉**：摘掉之后成片 APS 管线是空的，`endCapture` 断言失败直接 abort
（§15.2）。tilt 节点留在清单里、hybridraw 也在，只是这条固件的节点出图不可用，所以带子由 app 侧画。

### 15.4 带子为什么以前从来没写进成片：两个 bug

1. **校验太严**：`TiltShiftSave` 用的是 `JpegFile.verify()`，它要求整个文件以 EOI 结尾；带 gainmap 的 Ultra HDR
   成片永远不是（结尾是 gainmap 的 EOI）。于是每次都是 `rewritten still does not check out, keeping the camera's file`。
   柔化那次已经为同一个问题加过 `verifyMain`，这里没跟上。现在：`verify()` 不过时，若 `framesSane()` 成立就改用
   `verifyMain()`。
2. **相机换文件时把结果丢了**：`bake()` 发现 `photo.length() != original.length`（相机在我们处理期间把 draft 换成
   全尺寸文件）就返回 -1，而监视（watch）只在写出成功时才启动 —— 于是「交给监视」这句话后面什么都不会发生。
   现在返回 -2 表示「换文件了」，`rewrite()` 会等新文件落定再重做一次。

### 15.5 偏色：`mbOutputSizeDownScaleEnable` 是其中一半，另一半是相机的草稿（见 15.8）

同一场景、同一机位：

| 配置 | 成片尺寸 | 均值 RGB |
|---|---|---|
| 移轴默认（模式强制 `mbOutputSizeDownScaleEnable=false`） | 3072×4096 | 127 / 117 / **4**（没有蓝） |
| 移轴 + 恢复该开关 | 1536×2048 | 103 / 104 / **95** |
| 同场景普通拍照 | 3072×4096 | 117 / 109 / 96 |

恢复该开关后颜色正常，代价是 1536×2048。但**这不足以解释全部橙色**：同一套设置下 17:03 那张相机原文件仍是
橙色（221/103/14、903 KB 草稿），17:04 连拍两张却是中性（103/104/95、1.1 MB）。草稿/正式出图这条差异在相机侧，
模块只能照单接收——用户侧办法是再拍一张。

### 15.6 顺带修掉的：重写 JPEG 的颜色空间

`keepEverything` 会把相机原文件里的 APP2 **ICC 剖面**原样搬到重编码结果上，而我们的解码/编码是 sRGB
（`BitmapFactory` 默认转 sRGB），于是同一条剖面被应用两次：实测重写后的图蓝通道 4 → 39。现在：

- `JpegFile.metadata()` 跳过 `ICC_PROFILE` 段；
- `TiltShiftSave` / `NaturalSoftenSave` 解码时显式 `inPreferredColorSpace = SRGB`。

这条对**柔化**同样生效——它以前也是带着 P3 剖面重编码的。

### 15.7 实测（PKJ110，3.2.02 默认状态）

```
TiltShift: band centre 0.500,0.500 half 0.100 feather 0.140 angle 0° strength 1.000 (default)
TiltShift: blur 1536x2048 … radius 8px on half layer, 1741/2048 rows in 47 ms
TiltShift: band written to IMG20261206165628.jpg 381063 B
```

- 不崩（`Fatal signal` 0 次），带子写入成功；
- 逐带拉普拉斯方差：清晰带 45–50%（56285），上下模糊带 0.0–1.4，**带子是真的**；
- 颜色中性（99/102/91）。

### 15.8 还没做的

- **成片的颜色是相机自己给的，而且不稳定**：同一场景、同一套模块设置，17:03 那张相机原文件就是橙色
  （221/103/14），17:04 连拍的两张相机原文件是中性（103/104/95）。橙色那份只有 903 KB，是相机先落的
  **草稿**；正常那份 1.1 MB。也就是说「拍移轴偶尔整张橙色」是这台固件自己的出图问题，模块这一侧只能
  照单接收。可行的用户侧办法就是**再拍一张**（实测第二张起正常）。
- 成片只有 3 MP（恢复降采样后的尺寸）。要 12 MP 就得回到 `mbOutputSizeDownScaleEnable=false` 那条缺蓝的路，
  或者补回 `libCaptureBokeh.so` 让原生节点自己出图——后者在 §9/§14 已经证明会花屏。
- 带子的几何仍按预览参数或默认值（`half 0.10 / feather 0.14`），取景里看到的带子更宽；要贴合可用
  `persist.omnicam.tiltshift.geo` 覆盖，正式换算还没定。
- 预览参数在部分模式下报 `radius -1.0 / degree NaN`（日志里 `preview tilt params … NaN`），几何只能回落到默认。

### 15.9 本轮结论一句话

`拍移轴就闪退` 与 `成片没有移轴` 两件事都修好了（前者靠去掉 `tiltfix=mfnr` 这个默认，后者靠修 `verify`/重烘两处），
`整张橙色` 是相机固件自己的草稿/出图问题，只能靠再拍一张绕过。

## 16. 最终决定（2026-12-06，3.2.02）：移轴成片不支持，只保留预览

颜色这条追到最后是固件自己的出图问题：同一套设置下相机给的原文件时而中性（103/104/95）、时而整张橙色
（221/103/14；903 KB 的草稿），而**取景框一直是正常的**（截屏中心 104/96/82）。在能触到的所有配置里都不通：

| 配置 | 结果 |
|---|---|
| `tiltfix=mfnr`（旧默认） | 成片管线被摘空 → `endCapture` abort → **相机闪退** |
| `tiltfix=off`（保留 hybridraw） | 不崩，但成片缺蓝/整张橙色（§14.3 记的“花屏”） |
| 清掉 tag 的 tilt 字段 | 照样橙色 |
| 恢复 `mbOutputSizeDownScaleEnable` | 尺寸变 1536×2048，颜色时好时坏 |
| 补 `libCaptureBokeh.so` | §9/§14 已证明会花屏 |

所以按「只保留预览、成片标注不支持」收尾：

- `TiltShiftSave` **默认关闭**（`persist.omnicam.tiltshift.blur` 默认 `0`，`=1` 可为一版新固件重新打开）；
  代码与修好的校验/重烘路径都保留，不再改写任何成片。
- `TiltShiftCapture`：`tiltfix` 默认 `off`（老值一次性迁移），`tiltdown` / `tiltclear` / `tiltmeta` 全部退回
  「仅在显式设置时生效」，不再动相机的移轴成片路径。**崩溃不会再出现**（崩溃只在 `mfnr` 时发生）。
- 模块界面「其它模式 → 移轴」新增一条说明：取景有移轴、成片不支持，并写明原因。
- 3.2.02 出包前实测：装包后模块正常加载、进移轴拍照不崩（成片仍是相机自己的那张，模块不再插手）。

少数人仍想要带子的话：`setprop persist.omnicam.tiltshift.blur 1` 可以打开（3.2.01 起这条路径本身是好的，
它会把成片重写成带模糊的单帧 SDR，只是底层那张图有问题）。

## 17. 2026-12-06 晚：追到「管线配置非法」，并把两条路都验死了

这一轮把「为什么成片总是坏」追到了引擎内部的断言，并且确认**这台固件上不存在既颜色正常又不崩的配置**。

### 17.1 abort 的真正原因不是节点，是管线校验

tombstone 固定落在 `APSCaptureModeManager::endCapture+13040`。反汇编该处（`libAlgoProcess.so`，`endCapture` 在
`0x5b86ec`，+0x32f0 = `0x5bb9a4`）：

```
0x5bb9a4  bl   ...                      ; 拼日志前缀
0x5bb9ac  add  x1, ..., #0x98f          ; "pipeline_cfg_invalid"
0x5bb9c4.. 0x5bb9dc                     ; 打日志 -> 延时 -> abort()
```

也就是**引擎在收尾时校验「交上来的节点清单」与它自己的 trigger 决策是否匹配，不匹配就 abort**。所以：

| 交给引擎的清单 | 成片 | 相机 |
|---|---|---|
| 原样（hybridraw + tilt 节点，10-bit） | 花屏 | 不崩 |
| 去掉 hybridraw / 去掉 hybridraw+hdr_convert（8-bit） | **正常** | **abort（pipeline_cfg_invalid）** |
| 只去掉 tilt 节点 | 花屏 | 不崩 |
| 清掉 tag 的 tilt 字段 | 花屏 | 不崩 |

8-bit 那条能出正常颜色（17:37 实测 99.9/101.7/97.6，与文档 §9.3 的 126/129/124 同一量级），代价是收尾必崩；
不崩的那几条颜色又都是坏的。**两者不可兼得**。

### 17.2 顺带查清的两件事

1. **相机读的决策树是旧的**：设备上 `files/pop_port/oplus_camera_preview_decision_config.json` 是 362758 B、**0 处**
   `PREREQUISITES_TILT_SHIFT_MFNR`；模块 payload 里那份是 363208 B、2 处。也就是说「tilt → MFNR」的路由一直没铺上
   （APK 升级不会重跑 `service.sh`，所以铺的还是老 zip 里的文件）。已按 payload 重铺（md5 `139c68ea…`，owner/label 都对）。
   重铺后颜色仍未改善，说明**这条路由不在 JSON 决策树里生效**，真正做 trigger 决策的是
   `libAlgoProcess.so` 的 `APSCaptureAlgoTriggerDecision`。
2. **移轴模式的 use case 其实带 yuv**：`TiltShiftCapture` 的 `getSurfaceUseCase` 钩子原先挂在 `PhotoMode` 上，
   而移轴模式覆写了它，钩子从没被调用过（日志里一次 `use case …` 都没有）。现在同时挂到
   `TiltShiftPhotoMode` 上，实测它要的是 `sat_photo_full_size_case`（本来就带 yuv）——所以这也**不是**花屏的原因，
   但它排除了一个嫌疑，也修掉了一个「一直没生效」的钩子。

### 17.3 结论

要让移轴成片既颜色正常又不崩，只剩一条路：**改 `libAlgoProcess.so` 里的 capture trigger 决策表**
（让它对 tilt 请求选 MFNR 路线），这是二进制补丁级别的工作，风险与工作量都远大于本轮；
JSON 决策树、节点清单、use case、tag 字段这四条杠杆都已经逐一验死。

因此 3.2.02 按「只保留预览、成片标注不支持」出厂：带子关、不摘节点、不清 tag、不改尺寸，`tiltfix` 默认为空
（老值 `mfnr` 一次性迁移成 `off`），崩溃不再出现，界面写明原因。想继续，下一轮从这里开始：
`APSCaptureAlgoTriggerDecision::getAllPipelineNodes` 在 `libAlgoProcess.so` 里的符号位置与 `captureAlgoTriggerMode`
的构造。

## 18. 最终采用：把移轴模式隐藏（2026-12-06，3.2.02）

考虑到「只留预览」等于把一个只会产出坏成片的快门留给用户，最终改成**把这个模式从模式条里去掉**。

### 18.1 做了什么

| 位置 | 改动 |
|---|---|
| `module/payload_pkj110/camera_unit_config` | 五个摄像头的模式列表里删掉 `"tilt_shift_mode"`（7 处 → 2 处，只剩定义与 id），JSON 已校验 |
| `module/service.sh` | `com.oplus.feature.tilt.shift.photo.support` / `…fastvideo.support` 设成 **0**；`tilt_hidden_3_2_02` 标记 + 一次性删除 `mode_data.db` 让模式表重建 |
| `TiltShiftSave` | 默认关闭（`persist.omnicam.tiltshift.blur` 默认空；`=1` 才画带子） |
| `TiltShiftCapture` | 所有清单/尺寸/tag 的改动都退回「仅显式属性生效」；`tiltfix` 默认空，老值 `mfnr` 一次性迁移成 `off` |
| `OtherModesScreen` | 「其它模式 → 移轴」写明：取景有移轴、成片不支持及原因 |

### 18.2 现场验证（PKJ110，当天）

- 直接把 payload 的 `camera_unit_config` 铺到 `/data/adb/modules/ricoh_pop_x9u/payload_pkj110/`，绑定路径
  `/odm/etc/camera/config/camera_unit_config` 的 `tilt_shift_mode` 从 7 处降到 2 处；
- 预置项 `override_config_data.xml` 里 `com.oplus.feature.tilt.shift.photo.support` 由 1 改成 0，补上 fastvideo 0；
- 删掉 `databases/mode_data.db` 让模式表重建；
- 重启相机后**模式条里的「移轴」不再出现**（用户确认「好了，不见了」）。

### 18.3 想把它放回来的话

1. `camera_unit_config` 的五个列表里把 `"tilt_shift_mode"`（以及前一行 `"retro_camera_mode"` 的逗号）加回去；
2. `service.sh` 里两个 flag 改回 1；
3. 删掉 `/data/adb/modules/ricoh_pop_x9u/tilt_hidden_3_2_02` 和 `databases/mode_data.db`，重启相机。

回来之后仍然是坏成片——除非先解决 §17 的 `pipeline_cfg_invalid`（要改 `libAlgoProcess.so` 的 trigger 决策表）。
