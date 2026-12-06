# 拍照模式自然化：X8U（PKJ110）实测

2026-12-04，PKJ110，模块 3.1.91（设备）/ 3.1.92（仓库），自然化六项全开。

网友反馈“关闭锐化的选项全部失效”。逐项测下来，六项里只有两项真正作用到算法，其余三项在本机连要改的键都不存在，一项的钩子符号对不上。根因是这套实现照 X9 Ultra（PMA110）的 `conf_tuning_params.json` 与原生库写的，X8U 的同名文件、同名库是另一套内容。

## 结论

| 选项 | 配置层 | 运行时 | 结论 |
|---|---|---|---|
| 关闭 AI 细节增强 | `EnhanceNetParamsSet.configEnhanceNetParamsEnable` 置 0，八个子段的 `*BlendWeight` / `*MaskWeight` 一并归零；`usmStrength1X/3X` 在本机 JSON 里不存在 | 编辑副本被采用（`status` 写 `edited copy`），`configEnhanceNetParamsEnable` 实测为 0 | **已修**：库读到 0 会整段跳过 EnhanceNet，比只归零权重彻底 |
| 关闭局部对比度增强（LCE） | `TMCParamsSet.lceStrength` / `lceStrengthFace` 不存在，**0 项被改写** | 无（调参表无此键） | **已修（2026-12-06）**：改在算法入口 `TmcLdrEnhance::enhance` 的第一个 float 参数上，实测中心区局部反差 −33 %、全局色调不变；见「2026-12-06 实测」第 8 条 |
| 关闭落日特调 | `sunset_off` 正常写入 | `SunsetOff: sunset comparison at +0xab66a0 (w8)` / `sunset classifier off` | **生效** |
| 关闭长焦反差增强 | `TMCParamsSet.highZoomLceContrastParam` / `hightZoom200MLceParm` 不存在，**0 项被改写** | 无（调参表无此键） | **已修（2026-12-06）**：与 LCE 同一强度、只在 ≥10×（230 mm 等效）起效，30× 实测中心区局部反差 −25 %、中调 +15 %、广角端不动；见「2026-12-06 实测」第 9 条 |
| 关闭超长焦 AI 超分 | `gan_off` 正常写入 | `TeleSrOff: native hook failed: _ZN19HybridRawImplStage215enhanceDecisionE...` | **失效**：`enhanceDecision` 符号确实不存在，但超分类**不是死代码**（详见 `docs/NATURAL-LCE-DEEPDIVE.md` 第六节，本表旧结论已推翻） |
| 进一步柔化 | 0 % 不写 `soften`；调高会写 eps | `NaturalMode: eps instructions not found, library left as is` | **已修**：native 的 eps 注入在 X8U 上不成立，改为在成片上柔化（`hook/natural/NaturalSoftenSave`） |

成片 A/B（同一桌面场景，3072×4096，中心 60 % 区域拉普拉斯方差）：自然化开 9.2，原厂 9.1。**没有可测差异**。这张样张是纯桌面、无人脸、光线充足，EnhanceNet 本来就不出力，所以 A/B 说明不了 AI 细节那一项；要看出差别得拍人像或发丝。

## 证据

### 1. 本机调参 JSON 与代码假设的键完全不同

`/odm/etc/camera/conf_tuning_params.json`（11909 B，2026-11-11）顶层：

```
modelID, TMCParamsSet, NoiseParamsSet, FusionParamSet, CVMaskParamsSet,
Rgb2YuvParamsSet, BlackLevelParamsSet, EnhanceNetParamsSet
```

`TMCParamsSet` 只有 31 个键，与锐化/对比度相关的只有：

```
faceBackContrastScale = 1
low20XcontrastScale   = 1
high20XcontrastScale  = 0
SatuColorScale        = 1
HiZoomGtmScale        = 1
sunsetSatScale        = 1.7
sunsetBrightScale     = 1.0
```

`NaturalConfig` 找的 `usmStrength1X` / `usmStrength3X` / `lceStrength` / `lceStrengthFace` / `highZoomLceContrastParam` / `hightZoom200MLceParm` 一个都没有；`libOPAlgoCamHybridRaw.so` 里 grep 这些名字也全是 0 次。`docs/MODULE.md` 记的“原厂 1.2 / 1.3 / 1.4 / 1.6”是 X9U 的值，不适用于本机。

`EnhanceNetParamsSet` 这一半对得上：库里有 `EnhanceNetParamsSet`（3 次）、`BlendWeight`（18 次）、`PersonBlendWeight`、`petMaskWeight`，所以权重归零确实进了算法。

### 2. 超分钩子的符号在 X8U 的库里不存在

`gan_off.cpp` 挂的是 `_ZN19HybridRawImplStage215enhanceDecisionERbS0_S0_PK10APPSettingRKiS5_S5_S5_RKfRi`。设备 `/odm/lib64/libOPAlgoCamHybridRaw.so`（13 771 424 B）的 `.dynsym` 里：

- `HybridRawImplStage2` 成员 23 个：`processCore`、`configureWorkflow`、`updateTargetCropRegion`、`cropResizeTwoStep`……**没有 `enhanceDecision`**；
- 全库 `enhanceDecision` 命中 0 次。

所以 `hookExport` 失败，`gan_off` 文件写了但没人读。

### 3. 柔化的注入点类名不同

`natural_mode.cpp` 在 `libOPAlgoCamHDRTransformCamera.so` 里按 `_ZN18TmcDownTransModule29mergedGdfUpsampleAndCalOutput` 找函数，再在函数体里找 `mov/movk` 拼 1e-7 的指令对。

设备库（2 837 712 B）的 `.dynsym` 里没有 `TmcDownTransModule`（0 个），只有 `DownTransform` 类：

```
_ZN13DownTransform20refineSdrAndCalcMaskE...ffffffS3_S3_iiiiiiifbb   (2804 B)
_ZN13DownTransform25hdr2SdrSdrPlusAndCalcMaskE...ffffffb
_ZN13DownTransform20calSdrPlusNewAndMaskE...ffffffb
_ZN16HDRTransformImpl22HDR2SDRDownTransformCLEN9framework3ocl8CLBufferEiiiiii
```

带 6 个 float 参数的 `refineSdrAndCalcMask` 是 X8U 上的 guided-filter 入口候选，但函数名、参数布局都与 X9U 不同，现有 `findFunction` + 指令对搜索直接失败。

### 4. 关掉总开关不会撤掉调参 JSON

`NaturalMode.syncConfig`：

```java
String wanted = noAiDetail || noLce || noTeleContrast ? "ai=..." : "";
if (wanted.equals(appliedConfig)) return;      // appliedConfig 初值是 ""
```

进程重启后 `appliedConfig == ""`，`wanted == ""`，于是**直接返回，不删旧文件**。实测：把 `natural_mode` 改成 false、重启相机，`sunset_off` 与 `gan_off` 被删掉（它们的 `applied*` 初值是 `null`，会走到删除分支），但 `conf_tuning_params.json` 留在原地，`status` 仍写 `edited copy`，编辑继续生效。

修法：把 `appliedConfig` 的初值改成 `null`，与另外三个保持一致。

## 复现

```sh
# 六项全开，重启相机拍一张
adb shell am force-stop com.oplus.camera
adb shell am start -n com.oplus.camera/.Camera
adb shell input tap 540 1958
adb shell su -c 'cat /data/user/0/com.oplus.camera/files/jiege/natural/status'
adb shell su -c 'ls /data/user/0/com.oplus.camera/files/jiege/natural/'

# 逐项看原生日志
adb logcat -d | grep -aE "NaturalMode|SunsetOff|TeleSrOff"

# 验证编辑副本里哪些键真被改了
adb shell su -c 'cp /data/user/0/com.oplus.camera/files/jiege/natural/conf_tuning_params.json /sdcard/Download/conf_nat.json'
adb pull /sdcard/Download/conf_nat.json
```

## 已做

1. **AI 细节增强彻底关闭**（`NaturalConfig`）：`noAiDetail` 时把 `EnhanceNetParamsSet.configEnhanceNetParamsEnable` 置 0。`parseEnhanceNetParams` 的反汇编（`libOPAlgoCamHybridRaw.so` 0x753e3c 起）显示：取到该键后 `cmp w0,#0` / `cbz w0, 0x753fc8`，值为 0 直接跳到返回，子段权重根本不解析。所以只归零权重在 X8U 上不够，总开关必须一起关。
2. **总开关残留**（`NaturalMode`）：`appliedConfig` 初值从 `""` 改成 `null`。实测：关掉自然化后重启相机，`conf_tuning_params.json` 被删除，`status` 回到 `tuning json: stock`。
3. **界面标注**（`OtherModesScreen`）：X8U 上失效的三项开关各自显示原因（调参表无此参数 ×2 / 未接入超分路线），柔化那行说明改在成片上做，不再让用户以为开关在起作用。
4. **进一步柔化改在成片上做**（`hook/natural/NaturalSoftenBlur` + `NaturalSoftenSave`）：
   - 原生 eps 注入在 X8U 上不可能成立（见下文“剩余”第 3 条），所以柔化改到保存队列：`in.k.a(CameraPicture)` 里 `n == "jpeg"` 且 `o == "common"` 的成片才处理，人像（`portrait`）、夜景、高像素、POP、XPAN、移轴一律不碰。
   - 算法是软焦混合：半分辨率四趟盒滤波，再按 `alpha = 0.6 × √(滑块/100)` 全分辨率混回。半径 `0.008 × 短边 × 滑块/100`（半分辨率层）。60 % 时 3072×4096 是 radius 7 px、alpha 0.46。
   - 普通拍照是 Ultra HDR（主图 + 1536×2048 gainmap），`JpegFile.keepEverything` 负责搬回元数据与尾部帧并修正 MPF 偏移；新增 `JpegFile.verifyMain` 只校验主图自己的 EOI（原来的 `verify` 要求整个文件以 EOI 结尾，多图文件必然失败，实测就是卡在这里）。`framesSane` 再校验一次 MPF，任何一项不过就保持相机原样。
   - 写回后同样看住 2 分钟，防止相机随后用全尺寸原图覆盖。
   - 实测（3072×4096，中心 60 % 区域拉普拉斯方差）：原图 9.40、60 % 4.34、100 % 2.99；MPF 校验 `RESULT ok`，gainmap 349410 B 完整保留。`setprop persist.omnicam.natural.soften 0` 可关。

## 剩余（未修）

> **2026-12-05 更新**：本节 1、2 两条的结论已被新一轮实测部分推翻，完整证据见 `docs/NATURAL-LCE-DEEPDIVE.md`。要点：
> - X8U 的 hybridraw **不创建任何 OpenCL 内核**（`create=0`），LCE / 长焦反差 / 超分都在 CPU 路径上，所以「拦 CL 内核参数」这条路对 X8U 无效，改 JSON 键才是唯一路线；
> - 「超分是死代码」**不成立**：`AISuperResolution::process` 是导出符号，`processCore` 经 PLT 调用它，`GetSDSRParams` / `GetHighSRNoiseParams` / `updateHighSRNoiseModelParams` 全在调用表里。但返回值被调用点丢弃，不能空函数化，只能改上游分支；
> - `HiZoomGtmScale` 是**乘性**增益（GTM = Global Tone Mapping），「无增强」是 1 而不是 0；参照内嵌 CL 源码 `hdrLumDetail *= ((boost - 1) * w + 1)`，设 0 会压黑画面。
> - `ConfigParams::parseTMCParams`（`0x74fc7c`）的键↔偏移对应已确认：`+0x20`=`high20XcontrastScale`(0)、`+0x24`=`low20XcontrastScale`(1)、`+0x28`=`HiZoomGtmScale`(1)、`+0x2c`=`SatuColorScale`(1)、`+0x30`=`sunsetSatScale`(1.7)。

1. **LCE / 长焦反差**：X8U 的 `TMCParamsSet` 只有 `faceBackContrastScale`(1)、`low20XcontrastScale`(1)、`high20XcontrastScale`(0)、`SatuColorScale`(1)、`HiZoomGtmScale`(1)。`ConfigParams::parseTMCParams`（0x74fc7c）把这些值读进结构体 `+0x20 / +0x24 / +0x28 / +0x2c / +0x30`，但语义与 X9U 的 1.2–1.6 系数不同——OpenCL 内核里对比度增强是 `hdrLumDetail *= ((boost - 1) * w + 1)`，boost = 1 即无增强，设 0 反而会压平画面。在没弄清哪个偏移对应 LCE 之前不能改，否则会破坏成片。
   **2026-12-05 补充**：键↔偏移已确认（见上方更新框），且实测确认 X8U 的 hybridraw 不建任何 CL 内核（`create=0`），所以这些值只在 CPU 路径上用。下一步是 A/B 实测 `HiZoomGtmScale` 取 0.5 / 0.7（**不是 0**），必须先备份 `/odm/etc/camera/conf_tuning_params.json`（它是 f2fs 独立挂载点，可直接覆盖写，`mount -o bind` 对它无效）。
2. **超长焦 AI 超分 —— 旧结论「死代码」已被推翻（2026-12-05）**。`AISuperResolution::process` 是**导出符号**，调用方经 PLT 桩 `BL 0xca2a10` 进入；`processCore`（`0x786640`，13572 B）的调用表里 `AISuperResolution::init/process`、`GetSDSRParams`、`GetHighSRNoiseParams`、`updateHighSRNoiseModelParams`、`getModelIintRes` 全在。**超分在 X8U 上是活的**。下面这段保留作为「为什么静态扫 BL 会漏」的踩坑记录：

   - `_ZTV17AISuperResolution`（0xcd9c28）经 `.rela.dyn` 重定位后只有 `_ZN17AISuperResolutionD2Ev`(0x9b7168) 与 `D0Ev`(0x9b73d4) 两个析构槽，说明 `process` 不是虚函数，走虚表调用这条假设不成立；
   - 精确查重定位引用：`AISuperResolution::process`(0x9b8b04)、`HighSuperResolution::process`(0x9a6b08)、`GanEnhancer::process`(0x9c3090)、`HighSuperResolution::psotBilinear`(0x9a6d74) 的引用数全为 0 —— **但这只说明它不是直接函数地址引用，而 PLT 桩是另一条路，上一版漏了**；
   - 按 BL 指令编码（`(w & 0xFC000000) == 0x94000000`）扫描全部可执行 `PT_LOAD` 段零命中，同样因为 PLT 桩的目标是 `plt` 节内的跳板，不是函数体；
   - `configureWorkflow`（11140 B）的 `bl` 目标全是无符号内部函数，没有一条指向超分类。

   现在的约束：`processCore` 里 `0x788040..0x7880d0` 这段超分块，`AISuperResolution::process` 的返回值**被丢弃**（后接 `Stopwatch::stop`），所以不能把 `process` 做成空函数（它内部会改输出缓冲区），必须找到上游决定「走不走超分」的分支位。`libhybridraw_tuningparams.so`（364800 B）已排除：`GetStage2Params`(0x3c5c4, 124 B) 与 `GetGanEnhancerParams`(0x3c640, 556 B) 只是按倍率 `fcmp` 20.0 / 36.0 / 42.0 再 `csel` 返回参数表指针，不是开关。
3. **柔化的原生路径**（已由成片后处理绕过，这里留作记录）：全库没有 `1e-7` 的 float/double 常量（`95bfd633` / `48afbc9a…` 都是 0 次），`mov/movk` 拼 1e-7 的指令对也是 0 处，只有一处 `1e-6`。X8U 的 guided filter eps 既不是立即数也不在常量池里，可能由参数传入或写死在 OpenCL kernel 内，`natural_mode.cpp` 的定位方式整体不适用。现在改由 `NaturalSoftenSave` 在成片上做，`natural_mode.cpp` 那半在 X8U 上保持空转（`soften` 文件仍会写，没人读）。

## 与 Muse V4-test245 的交叉核对

`MUSE-X8U-V4-test245-KSU.zip`（工作区根目录，181 128 465 B；解包在 `work/v4_245/`）是同一作者的 X8U 分支，包名同样是 `local.jiege.hook`。反编译它的 15 个 dex 后逐项比对，结论是**这三项在 Muse 那边也没有修**：

| 项 | Muse 的做法 | 对 X8U 是否生效 |
|---|---|---|
| LCE | `NaturalConfig.apply` 与 `opus221/NaturalTeleContrast216.patchJson` 都把 `lceStrength(Face)?` 归零 | 否，原厂表无此键；与本模块现有代码逐字节等价 |
| 长焦反差 | `NaturalTeleContrast216` 把 `highZoomLceContrastParam` / `hightZoom200MLceParm` 数组元素填 **1.0**（`const-wide/high16 #3ff0`），不是 0 | 否，原厂表无这两个键；本模块 `NaturalConfig.java` 已照搬 1.0 语义 |
| 超分 | 无实现 | 否 |

证据要点：

- `NaturalTeleContrast216` 的 `TELE_CONTRAST_KEYS = {"highZoomLceContrastParam","hightZoom200MLceParm"}`，`patchJson(json, ai, lce, tele)` 在 `tele` 为真时对每个键取 `optJSONArray`，**取不到就 `continue`**——所以键不存在时是彻底的 no-op。`syncIfEnabled()` 由相机进程启动时的守护线程 `MuseNaturalTeleSync` 调用，**无机型门槛**，X8U 上照跑，只是空转。
- Muse 的 `syncIfEnabled` 把第三个参数硬编码成 `true`，即总开关一开就总是补长焦反差；本模块是跟随独立开关。
- Muse 的 AI 细节只归零 `.*(BlendWeight|MaskWeight)$` 和 `usmStrength(1X|3X)`，**没有**碰 `configEnhanceNetParamsEnable`；本模块比它多关一层总闸。
- 超分：全 15 个 dex 里 `AISuperResolution` / `HighSuperResolution` / `GanEnhancer` / `enhanceDecision` / `SuperResolution` / `superRes` 命中数**全为 0**，也没有 `gan_off` / `sr_off` 标记文件。`natural_no_tele_sr` 只在 `ModuleSettings` 里声明了一次，全库无任何读取点——连尝试都没有。
- `common/X8uProfile` 的 `supported()` 把 `Build.MODEL` 与 `PKU110` / `PKJ110` 比较后**两个分支都 `return true`**，是占位实现，不构成任何机型分流。
- Muse 未随包附带改过的调参表：`payload/` 下没有任何含 `lceStrength` / `highZoomLceContrastParam` 的 json。

X8U 原厂 `/odm/etc/camera/conf_tuning_params.json`（11909 B）实测：`TMCParamsSet` 共 31 个键，上述五个键全部缺失；`EnhanceNetParamsSet` 存在且含 `configEnhanceNetParamsEnable`，`EnhanceNetJDDGANParamsSet` 不存在。这就是两条 JSON 路径在 X8U 上必然空转的根本原因，Muse 与 OmniCam 都受同一限制。

复核用的中间产物：`work/v4_245/full.txt`（完整 dexdump，83 844 448 B）、`work/v4_245/dump_three.txt`（`X8uProfile` / `NaturalConfig` / `NaturalTeleContrast216` 三个类的切片）、`work/v4_245/conf_stock.json`（设备原厂表）。

## 2026-12-06 实测：这三个开关在 X8U 上为什么做不到

承接 `docs/NATURAL-LCE-DEEPDIVE.md` 第九节的四条「下一步」，这一轮跑完了，结论比上一版更硬。

### 1. 上一轮的 A/B 本身无效：调参表被改坏了 SELinux 标签

`/odm/etc/camera/conf_tuning_params.json` 不是普通文件，而是一个独立的 f2fs 挂载点（`/dev/block/dm-37` 直接挂在该路径上，`/odm` 本体是 erofs 只读）。上一轮用 `cp` 覆盖后**内容**确实写进去了（`md5` 对得上），但标签变成 `u:object_r:shell_data_file:s0`，相机进程（`untrusted_app`）打不开它：

```
NaturalMode: tuning json java.io.FileNotFoundException:
  /odm/etc/camera/conf_tuning_params.json: open failed: EACCES (Permission denied)
```

hybridraw 于是拿不到调参表、退回内置默认值——上一轮的 `work/natural/gtm_g0.jpg` 是在这个状态下拍的，**不能用**，`docs/NATURAL-LCE-DEEPDIVE.md` 第九节第 1 条说的 A/B 也就没做成。

修法（本轮已验证）：`/system/bin/chcon u:object_r:vendor_configs_file:s0 <文件>`。
`chmod` 在这条路径上是 `EPERM`：路径指向的是 erofs 只读的那个被覆盖 inode，只有 f2fs 里的内容可写，权限位改不了，所以它现在停在 `-rw-rw-rw- root root`。读的问题靠标签解决，写的内容靠 f2fs 承担。

### 2. 副本是「自引用」的：副本存在时改 /odm 不生效

`pop_path_remap.cpp` 在本进程内拦截 `open` / `openat` / `fopen`，把 ODM 路径改写成 `files/jiege/natural/conf_tuning_params.json`。`NaturalMode.syncConfig()` 自己也走同一个 ODM 路径读表，于是**它读到的就是副本**：

- 副本存在时改 `/odm` 的表，副本不跟着变，拍照仍用旧副本（上一轮 A/B 的第二个坑，`NATURAL-LCE-DEEPDIVE.md` 第七节 7.1 的「直接改原厂表」在自然化开启时不成立）；
- 副本重新生成 = 在已编辑的表上再编辑一次；把某个开关关掉时，它已经写进副本的编辑撤不回来。

已修（`NaturalMode.syncConfig`）：重新生成前先 `target.delete()`，强制读到真正的 ODM 表；异常分支的 `appliedConfig` 由 `""` 改成 `null`，避免「异常后永远不再重试」。

### 3. 调参表是「每次相机启动读一次」，不是每张照片读一次

删掉 `status` 再拍一张，`status` 不会重新出现 → 拍照时没有再次 `open` 调参表。由此：

- 改表必须重启相机进程；
- 重启相机同时把变焦复位成 1x —— 长焦项每次 A/B 都要人工把变焦拨回去。本轮用照片 EXIF 的 35 mm 等效焦距自动判定（`FocalLengthIn35mmFilm`：668 = 30x，23 = 1x），不靠目测。

### 4. 键↔偏移表上一版整体错了一位

`parseTMCParams` 的写法是「取下一个键的当前值当默认 → 存上一个键的值」，上一版按出现顺序对表，整表错位一格。逐个键核对后（每个键的 `str` 都在它自己那一段里完成）：

| 结构体偏移 | 键 | 原厂值 |
|---|---|---|
| +0x04 / +0x08 | deblueDetectThreshLowH / HighH | 180 / 218 |
| +0x0c / +0x10 | deblueDetectThreshS / V | 120 / 100 |
| +0x14 / +0x18 | deblueCorrectParam1 / 2 | 0.5 / 0.6 |
| +0x1c | ef1NormPercentile | 0.9999 |
| +0x20 | faceBackContrastScale | 1 |
| +0x24 | low20XcontrastScale | 1 |
| +0x28 | high20XcontrastScale | 0 |
| +0x2c | SatuColorScale | 1 |
| +0x30 | HiZoomGtmScale | 1 |
| +0x34 / +0x38 | sunsetSatScale / sunsetBrightScale | 1.7 / 1.0 |
| +0x3c / +0x40 | skyPropThresh / skyDarkenScale | 0.05 / 0.1 |

所以上一版「`+0x28` = `HiZoomGtmScale`，乘性增益，无增强是 1」那句话是错的：`+0x28` 是 `high20XcontrastScale`（原厂本来就是 0），`HiZoomGtmScale` 在 `+0x30`。

### 5. 这五个标量键在普通拍照里不出力（实测）

同场景、手机固定不动、同一段稳定光照（室内灯开、窗帘拉上），每组连拍 3 张，逐张核对 EXIF 在同一倍率：

| 改动 | 倍率 | mean | p10 | p50 | p90 | std | lap | sat |
|---|---|---|---|---|---|---|---|---|
| `SatuColorScale=3` | 1x | −0.8 % | −4.5 % | −1.0 % | ±0 | −0.1 % | +1.1 % | **+0.4 %** |
| `low20XcontrastScale=3` | 1x | −1.2 % | −4.0 % | −2.0 % | +0.1 % | −0.4 % | +0.6 % | −0.0 % |
| `HiZoomGtmScale=3` | 1x | −1.8 % | −4.9 % | −2.4 % | ±0 | −0.1 % | −0.6 % | +0.4 % |
| `high20XcontrastScale=3` | 30x | −0.5 % | +0.8 % | ±0 | +0.4 % | −0.5 % | −0.4 % | +0.6 % |

饱和度 ×3 都不动（`sat` 只差 0.4 %），其他指标全部落在测量噪声里；1x 下把 `configTmcParamsEnable` 置 0（关掉整个 TMC）也只有 +1.5 % mean / +4.5 % p10 的轻微提亮。也就是说普通拍照的成片并不由 TMC 参数主导。

### 6. 静态确认：这五个标量键在库里根本没被读

`GetTMCConfigParams()`（PLT `0xca02a0`）返回的就是 `parseTMCParams` 填的那个结构体。全库扫「调用之后对该指针做读」只有两个函数命中：

- `HybridRawImplStage2::processCore`：读 `+0x00`（`configTmcParamsEnable`）、`+0x44/0x48/0x50/0x54/0x58/0x5c`（各档小图尺寸）；
- `CvTmcMain::process`：读 `+0x00`、`+0x44`。

**五个标量（`faceBackContrastScale` / `low20XcontrastScale` / `high20XcontrastScale` / `SatuColorScale` / `HiZoomGtmScale`）以及 `ef1NormPercentile`、`sunset*`、`sky*` 全部没有任何读取点**——解析进结构体之后就被丢掉了。这与第 5 条的实测完全吻合，也解释了为什么把 `SatuColorScale` 写 3 都不动饱和度。

> 更正：本轮早先按「`getInstance` 之后对同一指针读」扫出的 26 处是误报（那一串偏移读的是 Fusion / JDD 自己的表，`GetFusionConfigParams` 是另一个函数 `0xca02e0`，和 TMC 无关）。上面按 `GetTMCConfigParams` 重扫的结论才是准的。

### 7. 结论与下一手

- 「关闭局部对比度增强（LCE）」**已用原生补丁做到**（第 8 条），全焦段生效。
- 「关闭长焦反差增强」**已用同一条指令 + 焦距门控做到**（第 9 条）：≥10×（230 mm 等效）才清零，广角端写回原值。
- 「关闭超长焦 AI 超分」结论不变：`AISuperResolution::process` 是活的、返回值被调用点丢弃，只能改上游分支或钩 `init` / `process`，仍需单独一轮。

### 8. LCE 的实现与实测（新增，`natural_mode.cpp` 的 `applyLce`）

`TmcLdrEnhance::enhance(...)` 的第一个 float 参数就是 LCE 强度，函数序言把它存进 callee-saved 寄存器：

```
00a95364: fmov s15, s0        ; 0x1e20400f
```

把这一条改写成 `fmov s15, wzr`（`0x1e2043ef`）即可让**转发出去**的强度变成 0，而 `s0` 本身没被改，函数里对原始参数的判断不受影响。做法与柔化的 eps 补丁同构：按符号名前缀 `_ZN13TmcLdrEnhance7enhance` 在 `libOPAlgoCamHybridRaw.so` 里找函数，在前 48 条指令里找唯一的 `fmov sD, s0`（D∈8..15），需要时改写、不需要时写回原指令，`mprotect` + `__builtin___clear_cache`，无 ABI 依赖。

实测（PKJ110，1x，同场景、同光照、手机固定，每组 3 张，中心 60 % 区域拉普拉斯方差）：

| 轮次 | mean | p10 | p50 | p90 | std | **lap** | sat |
|---|---|---|---|---|---|---|---|
| 关（旧包，无补丁） | 96.60 | 18.88 | 106.67 | 161.96 | 55.21 | **14.13** | 110.34 |
| 开（补丁） | 95.78 | 19.11 | 107.04 | 159.19 | 53.96 | **9.44** | 110.63 |
| 开（补丁，重装后复测） | 96.24 | 18.88 | 107.74 | 160.05 | 54.36 | **9.46** | 109.63 |

局部反差 **−33 %**，而亮度分位、饱和度、均值都在 ±1.7 % 内 —— 正是「只关 LCE、不动全局色调」的样子。

可逆性也已验证：删掉 `lce_off` 再切一次模式（触发 `setSoftenMode` → `applyLce`），`status` 回到 `lce: stock`，指令写回原值。`status` 现在多一行，例如 `lce: zeroed` / `lce: stock` / `lce: site missing`。

复核产物：`work/natural/disasmfn.py` / `tmc_keys.py` / `tmc_consumers.py` / `calls.py` / `fieldstore.py`（静态），`work/natural/ab.py` / `abrun.py` / `tele_rounds.py` / `probe_copy.py` / `prefs.py`（实测），`work/natural/dev/`（样张，文件名带轮次标签：`lce_base_*` 关、`lce_zero*_*` 开、`l_*` 为 30x 轮）。

### 9. 高倍率反差开关的实现与实测（`applyLce` 的第二用途）

X9U 上「关闭长焦反差增强」是把 `highZoomLceContrastParam` 的 10–20 / 20–30 / 30–60 / ≥60 倍四个桶填成 1——即**同一套 LCE 强度，只是按倍率分桶**。X8U 没有这张表，于是在同一个指令上做分桶：

- 标志文件 `tele_contrast_off`（`NaturalMode.syncTeleContrast`）表示开关打开；
- 原生侧 `applyLce()` 的目标状态 = `lce_off` 存在 **或**（`tele_contrast_off` 存在 **且** 当前 35 mm 等效焦距 ≥ 230 mm；23 mm 主机 10× = 230 mm）；
- 焦距来自 `soft_light.cpp` 已有的 `gFocalMm`（Java `SoftLight.nativeSetFocal` 上报），新增 `naturalSetFocalMm()` 只在跨越 10× 那一条线时重新判定一次，不是每帧改指令。

实测（同一会话、同场景、同光照，30×，EXIF 668 mm 核对）：

| 轮次 | mean | p10 | p50 | p90 | std | **lap** | sat |
|---|---|---|---|---|---|---|---|
| 对照（stock） | 71.43 | 24.33 | 41.14 | 150.43 | 52.10 | **3.06** | 72.07 |
| 长焦反差关 | 78.68 | 24.93 | 47.14 | 156.27 | 54.72 | **2.30** | 73.37 |
| 差 | +10.1 % | +2.4 % | +14.6 % | +3.9 % | +5.0 % | **−25.0 %** | +1.8 % |

局部反差去掉、中调整体抬起（局部提反差本来就会压中调），广角端的指令被写回原值——日志实证：`focal 23 → stock`、`focal 233 → zeroed (tele)`、`focal 23 → stock`。`status` 里的 `lce:` 行会区分 `zeroed`（全焦段）与 `zeroed (tele)`（高倍率门控）。

### 10. 副本读取的疑问：已解除（本条早期版本列为未解决）

早先看到 `status` 的 `tuning json:` 一行在重启、拍照后都停在 `stock`，一度怀疑 hybridraw 根本没打开这个路径。后来在变焦实测里 `status` 变成 `tuning json: edited copy`，说明副本**是**被读的：那一行由 `applyEps`/`applyLce` 也会写，进程刚起来时 `lastServed` 还是 false，就先落下了 `stock`；真正的 json 打开发生在稍后（变焦/建会话之后），并不是「副本没被读」。

`NaturalMode` 读原厂表仍改成绕过钩子的路径拼法（`/odm/etc/camera/./conf_tuning_params.json`，内核会解析掉那个 `.`）：先删副本再读原表会留下一个「算法正好在这一刻打开表就看到原厂值」的窗口，这个窗口在最早的实现里是真实存在的。

### 11. 超长焦 AI 超分：真正的开关在 APS 算法链，不在 hybridraw（2026-12-06 续，结论定案）

先说结论：**这一项已经能用，而且早就实现了**——`hook/natural/NaturalCapture.java` 在 `ApsProcessor.getAlgoFromApp` /
`createMetaItemInfo` 的返回值里，把 `aps_algo_upscale` 与 `aps_algo_yuvsr` 两个节点从算法链里摘掉（≥20× 才动，
且总开关与该行都开）。探针实测（`persist.omnicam.natural.srprobe`）：

```
NaturalCapture: getAlgoFromApp zoom 30.0 list [aps_algo_face_rectify, aps_algo_rotate_mirror, aps_algo_upscale, aps_algo_face_restore]
NaturalCapture: zoom 30.0: super-resolution nodes off -> [aps_algo_face_rectify, aps_algo_rotate_mirror, aps_algo_face_restore]
```

也就是说 30× 时引擎原本会拿到 `aps_algo_upscale`（把 hybridraw 的小裁切放大到 3072×4096、并补细节的那一步），
我们的钩子在交给 JNI 之前把它摘掉了。

而 native 那条路是死路，本轮已经证明并回退：

- 静态：全库只有 `HybridRawImplStage2::processCore` 一处调用 `AISuperResolution::init` / `process`（PLT `0xca2a00` / `0xca2a10`）；
- 运行：给 `processCore` 挂诊断钩子（钩子本身安装成功，没有 `native hook failed`）后，**1×、30×（668 mm）、60×（1380 mm，
  `zoom_ratio 60.0`、`aiHd_sdsr_enable=1`、`case_algo_name=ALGO_HYBRIDRAW_NIGHT`）一次都没被调用**，也没有库自己的
  “AI SR process cost” 日志；
- X8U 的成片日志走的是 `OCamHybridRawV3` / `OPAlgoCamHDRTransform`，即 stage-2 那段代码不在这条路径上。

所以 `gan_off.cpp` 里我加过的 `AISuperResolution::init` 钩子（让 init 返回失败以跳过超分）和 `processCore` 诊断钩子都已
**回退**，工作区恢复成只有 `enhanceDecision` 一条（X9U 用）；`naturalFocalMm()` 这个只为它加的导出也一并删掉。

> 顺带一条实测纪律：`persist.omnicam.natural.srprobe`、`persist.omnicam.oclprobe`、`persist.omnicam.loglut.preview`、
> `persist.omnicam.filldebug` 这些探针**开着会逐帧打日志**，30× 连拍时肉眼可见卡顿（用户当场报「拍的时候很卡」）。
> 清空后复测：预览层 `droppedFrames 0 / jankyFrames 0 / averageFPS 29.9`。测完必须清干净——清空要用
> `setprop <key> ""`，adb 多层转义会把空串吃掉，写成设备上的 .sh 再用 `su -c sh` 执行才可靠
> （`work/natural/clear_props.sh`，其中也包含下面那个 `srkeep`）。

#### 11.1 一次真死锁（已修）：不要把补丁放进 `open()` 钩子

第一版把 `applyLce()` 也加到了 `naturalRemapPath()`（`open()` 钩子）里，结果**拍一张就卡死成 ANR**。
原因正是本文件顶部注释警告过的：`open()` 可能在动态链接器持锁时被调用（调参表就是库加载期读的），
而 `applyLce()` 首次执行要 `dl_iterate_phdr` 去等那把锁。修法两条：

- `naturalRemapPath()` 里不再调 `applyLce()`；
- `applyLce()` 不再在调用者线程上跑：`scheduleLcePatch()` 派一个 detached worker（`lcePending` 去重），
  变焦上报（UI 线程）与 `setSoftenMode`（模式切换）都只投递、不在原线程改代码页。

修完复测：1× 连拍两张无 ANR、无崩溃；30× 单张 2.5–5.9 s。

#### 11.2 「30× 变慢」的归因：不是摘超分节点

一度怀疑摘掉 `aps_algo_upscale` 让引擎走了慢的回退路径。用新加的探针 `persist.omnicam.natural.srkeep`
（非空 = 保留原厂算法链，供测量用）做了同场景对照，每档各两张、不重启、不动变焦：

| 算法链 | 30× 单张耗时 |
|---|---|
| 保留原厂（`srkeep=1`） | 5.9 s / 3.1 s |
| 摘掉超分节点（开关生效） | 4.9 s / 2.5 s |

同一量级，摘节点**没有**变慢。同期测到的 15–19 s 是设备被别的东西拖住了：当时在跑一条 `find /data` 全盘扫描，
并且 `com.heytap.accessory` 自己 ANR（堆栈是它的 `ProviderKey` 锁，与相机、与本模块无关）。
教训：**不要在有拍摄任务的设备上跑全盘 find**。



