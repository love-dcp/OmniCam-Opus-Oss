# 拍照模式自然化 · 剩余三项深挖记录（2026-12-05）

PKJ110（Find X8 Ultra），模块 3.1.98（versionCode 624）。
承接 `docs/NATURAL.md` 的「剩余（未修）」三条：LCE、长焦反差、超长焦 AI 超分。

本轮工作的核心是**推翻上一版的两个判断**，并把 X8U 的 OpenCL 结构彻底摸清。

## 一、结论速览

| 项 | 上一版结论 | 本轮结论 |
|---|---|---|
| LCE 不走 OpenCL，只能改 JSON 键 | 不知道 X8U 用哪个键 | **已定位**：`TMCParamsSet` 的五个标量键是 hybridraw 唯一的对比度语义入口，`HiZoomGtmScale` 是乘性增益（1 = 无增强），不是「设为 0 才关」 |
| 「超分是死代码」 | 上一版判定无调用者 | **推翻**：`AISuperResolution::process` 是导出符号，`processCore` 经 PLT 调用它；但**返回值被调用点丢弃**，不能空函数化 |
| 「hybridraw 不建 OpenCL 内核」 | 本轮实测确认（create=0） | 成立，但需补充：内核数全来自 `libAlgoProcess.so`（人像散景/美颜） |

## 二、OpenCL 三层结构（X8U）

这是本轮最重要的认知修正。之前一直以为「hook `libOpenCL.so` 的 `clCreateKernel` 就能拦住所有内核参数」，实际结构是三层：

### 第 1 层：ICD loader `/vendor/lib64/libOpenCL.so`

导出 175 个 `cl*` 入口，但**每个都是尾调用桩**，没有实现：

```
adrp x8, #0x10000
ldr  x8, [x8, #0x230]      ; 取 ICD dispatch 表
ldr  x8, [x8]              ; 解一层
cbz  x8, fail
ldr  x16, [x8, #0x118]     ; 取目标函数指针
br   x16                   ; 尾调
```

所以 hook 这一层是**有效但不够**的：能拦到调用，但拿不到「谁在调用」的语义，而且 ICD 内部还有自己的派发。

### 第 2 层：ICD `/vendor/lib64/libOpenCL_adreno.so`

19.6 万字节，被 strip，**无 `.symtab`**。`.dynsym` 只导出 7 个函数：

```
clIcdGetPlatformIDsKHR
clGetExtensionFunctionAddress
clGetMLInterfaceQCOM
...
```

**不导出** `clCreateKernel` / `clSetKernelArg` / `clReleaseKernel`。所以对 ICD 用 `dlsym` 找这三个名字必然失败——这是上一版「钩子挂不上」误判的来源。

### 第 3 层：ICD 内部真实实现 `qCLDrvAPI_*`

| 符号 | 偏移 | 大小 |
|---|---|---|
| `qCLDrvAPI_clCreateKernel` | `0x1bd50` | 212 B |
| `qCLDrvAPI_clSetKernelArg` | `0x1bfd0` | 184 B |
| `qCLDrvAPI_clReleaseKernel` | `0x1bf00` | 208 B |

对照：`qCLDefaultAPI_clCreateKernel`（`0x23590`）等是 **12 字节的默认失败桩**：

```
bti c
mov x0, xzr      ; return NULL
ret
```

不是真实现。之前把它当实现找，自然会得出「钩不上」。

**取址方式**：ICD 被 strip 但保留 `.dynamic`，所以用 `dl_iterate_phdr` 拿 `dlpi_addr`（比解析 `/proc/self/maps` 稳，后者在 hook 内调用可能触发递归/锁竞争），再手工遍历 `PT_DYNAMIC`，从 `DT_SYMTAB` / `DT_STRTAB` / `DT_GNU_HASH` 推出符号表。Android 库大多没有 `DT_HASH`，必须靠 GNU hash 反推符号数：

```cpp
size_t gnuHashSymbolCount(const uint32_t *hash) {
    uint32_t buckets = hash[0], symoffset = hash[1], bloomSize = hash[2];
    const uint32_t *bucket = hash + 4 + bloomSize * 2;
    uint32_t best = 0;
    for (uint32_t i = 0; i < buckets; ++i) if (bucket[i] > best) best = bucket[i];
    if (best < symoffset) return symoffset;
    const uint32_t *chain = bucket + buckets;
    uint32_t index = best;
    while (!(chain[index - symoffset] & 1u)) ++index;
    return static_cast<size_t>(index) + 1;
}
```

## 三、hybridraw 的 CL 解析方式：全运行时 dlsym

`libOPAlgoCamHybridRaw.so` 的 `.dynsym` 里**没有任何 `cl*` 导入符号**。全部走 `CLApi::initApis()` 的运行时 `dlsym`，而且只报失败的：

```
hybridraw: CLApi::initApis()->dlsym symbol <clImportMemoryARM>,
           warning: undefined symbol: clImportMemoryARM
```

其余静默成功。这意味着**静态分析看不到 CL 依赖**，只能看运行时。

## 四、实测：hybridraw 在 X8U 上不创建 OpenCL 内核

这是本轮的关键实测，直接否掉了「拦内核参数」这条路。

CL 引擎确实起来了：

```
hybridraw: CLEngine::createInstance()->Info: finished, ptr=0xb400007d56a32e40.
hybridraw: CLEngine::initRuntime()->Info: deviceName={QUALCOMM Adreno(TM) 830}.
hybridraw: ocl_engine_init elapsed time: 4.553 ms
hybridraw: CLBinaryMgr::loadCache()->cache size: 8416
hybridraw: CLBinaryMgr::loadCache()->cache tag:<b8157939-9816-492e-93e7-50c0f1f6af5c>
```

但**从未出现** `myKernel()->Error`、`CLEngine::runKernel`、`createKernels` 这三类日志。计数器佐证：

```
NaturalLce: counters: create=536 setArg=200 release=194
```

536 次 `clCreateKernel` 逐个查名，全部来自 `libAlgoProcess.so`（人像散景/美颜/景深内核族）：

```
guidedFilter_*
fusionRefineOutToBokeh*
boxfilter*
bigFacePreProcess*
yuv2Rgb_crop_resize_quantize*
```

以及 OplusSeg 的深度/对齐内核（`warp_*`、`distortionTransform*`、`cal_dpt_fusion_prop_step*`、`local_awb_align_*`、`stereo_heuristic_candidates`、`hollow_heuristic_calc_cost*`）。

**结论**：X8U 的 LCE / 长焦反差 / 超分都在 hybridraw 的 CPU（或 HVX/DSP）路径上，不在 OpenCL 上。唯一的 LCE 相关 CL 内核（`lce_enhance_apply_fp16_c1` 等）存在于 `.rodata` 源码字符串里，但运行时从未编译。→ **改 JSON 键是唯一可行路线**。

## 五、TMC 参数键与结构体偏移

### 5.1 `ConfigParams::parseTMCParams`（`0x74fc7c`）

反汇编后是 20 多段完全相同的模式：`configTmcParamsEnable` 当作总闸，每个键走一次 `getInt`/`getDouble`，读进全局结构体（`adrp x23, #0xcf3000; ldr x23, [x23, #0x810]`）的连续 `float` 偏移。

| 结构体偏移 | 键名 | 原厂值 |
|---|---|---|
| `+0x04` | `deblueDetectThreshLowH` | 180 |
| `+0x08` | `deblueDetectThreshHighH` | 218 |
| `+0x0c` | `deblueDetectThreshS` | 120 |
| `+0x10` | `deblueDetectThreshV` | 100 |
| `+0x1c` | `ef1NormPercentile` | 0.9999 |
| `+0x20` | `faceBackContrastScale` | 1 |
| `+0x24` | `low20XcontrastScale` | 1 |
| `+0x28` | `high20XcontrastScale` | **0** |
| `+0x2c` | `SatuColorScale` | 1 |
| `+0x30` | `HiZoomGtmScale` | 1 |
| `+0x34` | `sunsetSatScale` | 1.7 |
| `+0x38` | `sunsetBrightScale` | 1.0 |

> **2026-12-06 更正**：本表初版整表错位了一格（`+0x20` 被写成 `high20XcontrastScale`、`+0x28` 被写成 `HiZoomGtmScale`）。`parseTMCParams` 的写法是「先取下一个键的当前值当默认、再存上一个键的值」，按出现顺序对表就会整体错一格。逐个键核对 `str` 与它自己那一段之后，正确对应如上；见 `docs/NATURAL.md` 的 2026-12-06 一节第 4 条。

每个键读失败都走同一条 `__android_log_print(ANDROID_LOG_ERROR, tag, "…%s…", key)`，即「读不到就用默认」。

`configTmcParamsEnable` 是总闸：为 0 时整段 `storeb wzr` 后直接返回。

### 5.2 关键判据：`HiZoomGtmScale` 不是「设 0 才关」

上一版会想说「长焦反差 = `HiZoomGtmScale`，设 0 即可」。这只对了一半。

`GTM` = Global Tone Mapping，是**乘性增益**。参照 hybridraw 内嵌的 OpenCL 源码字符串：

```
dstVal = dstVal + lceVal                       // lce_enhance_apply_fp16_c1，加性，str=0 即无增强
hdrLumDetail *= ((boost - 1) * w + 1)          // 对比度增强，boost=1 即无增强
```

所以对 GTM 这类乘性项，**「无增强」是 1，不是 0**；设 0 会把高光压成黑。这与 X9U（Muse 用的机型）的 `highZoomLceContrastParam` 数组语义不同——那是加性系数表，填 1.0 才是「无增强」（Muse 在 `NaturalTeleContrast216` 里就是填 `const-wide/high16 #3ff0`）。

> **2026-12-06 更正**：上面这段是从**内嵌但从未编译**的 CL 源码推的，而 X8U 的 hybridraw 一个 CL 内核都不建（见第四节）。实测把 `HiZoomGtmScale` 取 3（1x）与 `high20XcontrastScale` 取 3（30x）都没有可测效果；这两个键真正的消费者是 `JDDEnhancer::updataWeightParams` 和 `ProProcessWeightMapsTele2F/3F::process`（见 `docs/NATURAL.md` 2026-12-06 一节第 5、6 条）。「取 0 会压黑」这条不再作为依据，但「不要把这些键当 LCE 开关」这个结论更强了。

### 5.3 键在库里的引用点（`adrp` + `add` 配对）

用 `capstone` 按 0x40000 分块扫 `.text`（整个 7 MB 一次性 `md.disasm` 会返回空迭代器），每对 `adrp`/`add` 的立即数按 AArch64 编码手工解：

| 键 | `adrp` 位置 | `add` 目标 |
|---|---|---|
| `configTmcParamsEnable` | `0x74fcac` | `0x2abd85` |
| `faceBackContrastScale` | `0x74ff78` | `0x2a7d1c` |
| `low20XcontrastScale` | `0x74ffcc` | `0x28dde8` |
| `HiZoomGtmScale` | `0x7500c8` | `0x28ddfc` |
| `high20XcontrastScale` | `0x750020` | `0x29377f` |

全部落在同一个函数（`0x74fc7c` 起），读入顺序与结构体偏移严格对应：`0x74ff78` 对应 `+0x20`（`faceBackContrastScale`）、`0x74ffcc` 对应 `+0x24`（`low20XcontrastScale`）、`0x750020` 对应 `+0x28`（`high20XcontrastScale`）、`0x7500c8` 对应 `+0x30`（`HiZoomGtmScale`）。

> **2026-12-06 更正**：本表初版把 `HiZoomGtmScale`（`0x7500c8`）与 `high20XcontrastScale`（`0x750020`）的名字对调了，跟随 5.1 的错位一并更正。`work/natural/tmc_keys.py` 能一条命令重新导出完整对应关系。

**capstone 坑**：`adrp` 的 `op_str` 立即数在 capstone 5.0.7 里已经是**绝对页地址**（`#0x28d000`），不要再叠加 `ins.address & ~0xfff`。用错了会一个都匹配不上。

## 六、超分：上一版「死代码」结论被推翻

上一版扫「BL 直接跳函数体」零命中，就判定死代码。**错的**。

`AISuperResolution::process` 是**导出符号**，调用方走 PLT 桩：

```
BL 0xca2a10        ; → PLT:AISuperResolution::process
```

`processCore`（`0x786640`，13572 B）的调用表里这些全在：

- `AISuperResolution::init` / `AISuperResolution::process`
- `GetSDSRParams`
- `GetHighSRNoiseParams`
- `updateHighSRNoiseModelParams`
- `getModelIintRes`

**超分在 X8U 上是活的。**

但有一个约束：`processCore` 里 `0x788040..0x7880d0` 这段超分块，`AISuperResolution::process` 的返回值**被丢弃**（紧接着就是 `Stopwatch::stop`）。所以：

- 不能把 `process` 做成空函数——它内部会改输出缓冲区。
- 要做「关闭超分」，必须找到上游那个决定「走不走超分」的分支位，而不是把 `process` 拦掉。

## 七、验证手法（本轮新建立，可复用）

### 7.1 直接改原厂调参表的真实文件

`/odm/etc/camera/` 是 erofs（只读），但 `conf_tuning_params.json` **本身是 f2fs 的独立挂载点**（`/dev/block/dm-37`），可以直接覆盖写：

```bash
adb push test.json /data/local/tmp/test.json
adb shell su -c "cp /data/local/tmp/test.json /odm/etc/camera/conf_tuning_params.json"
adb shell su -c "md5sum /odm/etc/camera/conf_tuning_params.json"
```

**坑**：`mount -o bind` 对这个文件**不生效**（挂载表里有条目但内容仍是原文件，`md5sum` 立刻暴露），而且 `cp` 会直接覆盖真实文件。所以**必须先备份**：

```bash
adb shell su -c "cat /odm/etc/camera/conf_tuning_params.json" > work/natural/stock_conf.json
# 恢复
adb push work/natural/stock_conf.json /data/local/tmp/stock_conf.json
adb shell su -c "cp /data/local/tmp/stock_conf.json /odm/etc/camera/conf_tuning_params.json"
```

本轮已误覆盖一次（`HiZoomGtmScale=0` 被写进真实文件），随后按 md5（`fd22f27388d97bfad8123c7aee33b38a`）、8 字节数（12204）、`HiZoomGtmScale=1` 三重校验恢复。

> **2026-12-06 更正（这一节当时漏了两条，导致上一轮 A/B 无效）**：
>
> 1. **写完必须修标签**。`cp` 之后文件的 SELinux 标签会变成 `shell_data_file`，相机进程打不开，hybridraw 退回内置默认值——成片看着正常，实际调参表完全没被读到。每次 `cp` 后补一条：
>    `adb shell su -c "/system/bin/chcon u:object_r:vendor_configs_file:s0 /odm/etc/camera/conf_tuning_params.json"`
>    验证：`ls -laZ` 应显示 `u:object_r:vendor_configs_file:s0`，且 logcat 里不能再出现 `NaturalMode: tuning json ... EACCES`。`chmod` 对这条路径是 `EPERM`（挂载点指向 erofs 的只读 inode），权限位改不动，只能改标签。
> 2. **自然化开启时改 /odm 不生效**。只要 `files/jiege/natural/conf_tuning_params.json` 存在，模块自己的 `open()` 钩子会把每一次对 ODM 路径的打开改写成那个副本——包括 `NaturalMode` 自己读表。A/B 必须改**副本**（或在副本不存在时改 ODM），而且调参表是**每次相机启动读一次**，所以改完要重启相机；重启会把变焦复位到 1x。
> 3. 判定倍率别靠目测：照片 EXIF 的 `FocalLengthIn35mmFilm`（668 = 30x，23 = 1x）比截图可靠。本轮的工具：`work/natural/abrun.py`（`runcopy` / `runsame` / `runzoom` 三种模式）、`work/natural/tele_rounds.py`、`work/natural/probe_copy.py`。

### 7.2 探针开关

```bash
adb shell su -c "killall -9 com.oplus.camera"
adb shell su -c "setprop persist.omnicam.oclprobe 1"
adb shell su -c "logcat -c"
adb shell su -c "am start -n com.oplus.camera/.CameraActivity"
```

必须先杀进程再设属性再清日志，否则会以为探针没生效（假象）。

### 7.3 坐标

`ViewImage` 把 1080×2376 的截图缩到约 480×1080 显示，**目测坐标要 ×2.25**。实测：

- 理光 GR 标签 = `(799, 2166)`
- GR 模式快门 = `(535, 1938)`
- 普通拍照快门 ≈ `(551, 1896)`

整屏问「哪个标签高亮」不可靠，先 `im.crop((0,1850,1080,2376))` 再问。

## 八、代码现状

### 8.1 `app/src/main/cpp/natural_lce.cpp`（约 450 行，新增）

三个 hook 入口（`hookedCreateKernel` / `hookedSetArg` / `hookedReleaseKernel`），无锁 1024 槽句柄→种类缓存，256 词 Bloom 过滤只打首次见到的内核名，12 类内核家族计数。

`hookedSetArg` 是每帧热路径，刻意做窄：一次原子自增 + 计数判断 + `refreshFlags()`（≤500 ms 读一次标志文件，快路径两次原子读），命中才拦截。

内核参数位表：

```cpp
constexpr unsigned char kStrengthArgs[kKindCount][3] = {
    {0xff, 0xff, 0xff},  // kOther
    {8, 9, 10},          // kLceApply: str, strFace, strSkin
    {8, 0xff, 0xff},     // kLceModulation: lceStr
    {12, 13, 0xff},      // kTmcef1: backEN, clothEN
};
```

**注意**：本轮实测证明这套在 X8U 上不会被触发（hybridraw 不建内核），保留它只为 X9 系机型，不应再当作 X8U 的修复手段。

### 8.2 `NaturalConfig.java` 的两个空转分支

```java
if (noLce) {
    zeroMatching(root.optJSONObject(TMC_SECTION), LCE_STRENGTH);   // X8U 无 lceStrength → 无操作
}
JSONObject tmc = root.optJSONObject(TMC_SECTION);
if (noTeleContrast && tmc != null) {
    for (String name : TELE_CONTRAST) {
        JSONArray scales = tmc.optJSONArray(name);
        if (scales == null) continue;                               // X8U 无此键 → 直接跳过
        ...
    }
}
```

`LCE_STRENGTH = Pattern.compile("lceStrength(Face)?")`、`TELE_CONTRAST = {"highZoomLceContrastParam","hightZoom200MLceParm"}` 都是 X9U 的键名，X8U 一个都没有。**这是「三个开关不生效」的直接原因**。

## 九、下一步

> **2026-12-06 更新**：下面第 1、2、4 条已经做完，结论是「调参表这条路走不通」，细节见 `docs/NATURAL.md` 的 2026-12-06 一节。做完之后的剩余项：

1. ~~**A/B 实测 `HiZoomGtmScale`**~~ → 已测：1x 取 3、30x 取 `high20XcontrastScale=3` 都无可测效果（1x 下连 `SatuColorScale=3` 都不动饱和度）。
2. ~~**确定 LCE 的真实键**~~ → 已定：表里没有 LCE 强度项。五个标量的消费者是 `JDDEnhancer::updataWeightParams` 与 `ProProcessWeightMapsTele2F/3F::process`，都是 AI 细节 / 长焦权重图，不是 LCE。
3. **LCE 改走钩子** → **已做完（2026-12-06）**：`TmcLdrEnhance::enhance(...)` 的第一个 float 参数（序言 `fmov s15, s0`）是 LCE 强度，把这一条改写成 `fmov s15, wzr` 即可清零，实测中心区局部反差 −33 %、全局色调 ±1.7 %，且可运行时写回。实现在 `natural_mode.cpp` 的 `applyLce()`，见 `docs/NATURAL.md` 2026-12-06 一节第 8 条。
3b. **长焦反差也做完了（2026-12-06）**：同一条指令加焦距门控——`tele_contrast_off` 存在**且** 35 mm 等效焦距 ≥ 230 mm 才清零，广角端写回原值；30× 实测局部反差 −25 %。见 `docs/NATURAL.md` 第 9 条。
3c. **调参表结论再收紧**：按 `GetTMCConfigParams()` 重扫全库，`faceBackContrastScale` / `low20X` / `high20X` / `SatuColorScale` / `HiZoomGtmScale` 等标量**根本没有读取点**（只有 `configTmcParamsEnable` 与几个尺寸被读）。本文件第 5.1 节说的「五个标量是唯一的对比度语义入口」不成立。
4. ~~修 `NaturalConfig.java` 的 X8U 分支~~ → 类注释已按实测更正；`noLce` / `noTeleContrast` 的 X9U 键保留但确认在 X8U 上空转，界面上仍标注原因。
5. **超分上游分支位**：定位 `0x788040..0x7880d0` 之前的前置 `cbz`/`tbnz`；返回值被丢弃，只能改分支判断或钩 `AISuperResolution::init/process` 的入参。
6. 清理诊断代码：`native_entry.cpp` 的 `loaded #N`（前 40 条）、`natural_lce.cpp` 的计数器与 family 统计，收进 `oclprobe`/`nativeoff` 开关。
7. 出 3.1.99 包（3.1.98 只有 APK）。按项目规则，**出包前先做内存泄漏与卡顿检查**（见 `.workbuddy-ai/memory/MEMORY.md`）。

## 十、本轮产物

- `work/natural/libOPAlgoCamHybridRaw.so`（13 771 424 B）
- `work/natural/libOpenCL.so`（ICD loader）
- `work/natural/libOpenCL_adreno.so`（ICD，19.6 万字节）
- `work/natural/stock_conf.json`（原厂调参表，12204 B，md5 `fd22f27388d97bfad8123c7aee33b38a`）
- `work/natural/conf_tuning_params.json`（原始拷贝，11909 B，当时快照）
- `work/natural/test_gtm0.json`（`HiZoomGtmScale=0` 的测试副本，**未验证，勿直接使用**）
- `module/omnicam-muse-Opus-3.1.98.apk`（已签名已安装，624）
