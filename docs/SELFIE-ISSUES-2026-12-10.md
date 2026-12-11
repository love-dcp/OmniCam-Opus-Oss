# 前置自拍两项问题分析与修复记录

日期：2026-12-10  
设备：PKJ110（X9U）  
模块：OmniCam Opus 3.6.5（versionCode 677）  
固件分析：[X9U-COLOROS-17.0.2.300-ANALYSIS.md](X9U-COLOROS-17.0.2.300-ANALYSIS.md)

本文只记录两个优先问题的现场证据和处理状态：

1. POP 模式前置自拍卡死。
2. 照片模式前置自拍脸部偏色，而人像模式相对正常。

图片只读取路径、大小、元数据和程序化像素统计，不加载原图预览。

## 一、当前结论

### 1. POP 前置卡死

前置 POP 已从错误的后置 25MP 请求路径中隔离，保留原厂前置请求、尺寸和人脸算法路径。根据现场连续多张自拍的结果，预览、快门和保存均已恢复正常；最终稳定包仍需按第六节回归。

### 2. 照片模式前置偏色

模块关闭后的两张样张被用户肉眼确认正常，因此不能把正常的原厂暖肤色当成故障继续纠红。模块开启后出现红、青、黄变化，说明自动后处理本身才是需要修复的环节。

本次对照得到的关键结论是：

- 早期“模块开关前后 APS 算法链完全一致”的判断不完整。后续按算法模式和帧数核对后发现，故障组实际进入了 `ALGO_HYBRIDRAW_DAYTIME_2DOL`，而不是原厂的 `ALGO_HYBRIDRAW_DAYTIME`。
- 根因是 PKJ110 的 25MP 解锁配置误删了 `ALGO_HYBRIDRAW_DAYTIME_2DOL` 两个分支上的 `turboRawNightLimiter=true` 和 `isSupportHR2Dol=true` 门槛。该节点同时可被前置普通照片模式命中，导致前置进入 `featureType=61`、5 帧、`preCollectFrameCount=4` 的错误链路。
- 修复只恢复这两个前置门槛，不改该节点的 `algoResult`，因此后摄 QBC/25MP 解锁内容保持不变。
- 模块开启日志明确显示 `FillLight: still fill off`，AI 人脸补光不是本次偏色的来源。
- 2026-12-10 20:40 在模块总开关完全关闭的条件下重新拍摄两张。程序化统计显示肤色偏暖、`Cr` 偏高，但用户肉眼确认两张都正常；因此暖肤色统计不能再单独作为“偏色故障”的判据。
- 真正需要修复的是模块开启后自动改写正常成片，导致相册中出现红、青、黄反复变化。AI 人脸补光仍未参与，不是该问题的主因。
- 旧测试包的修复只压低 `Cr`，没有同步恢复 `Cb`，结果从偏红变成了黄绿、发青和局部残红。
- 当前源码仍保留实验性的 `Cr/Cb` 修正，但已改为默认关闭，不再自动改写正常成片。

## 二、模块关闭与模块开启的日志差异

### 2.1 证据文件

模块关闭组：

- 日志：`selfie-alloff-20261210.log`
- 样张：`device-artifacts/reference/IMG20261210152630.jpg`
- 样张：`device-artifacts/reference/IMG20261210152634.jpg`

模块开启组：

- 日志：`device-artifacts/20261210-1755-newpack/lspd-modules.log`
- 样张：`device-artifacts/20261210-1755-newpack/IMG20261210175508.jpg`
- 样张：`device-artifacts/20261210-1755-newpack/IMG20261210175626.jpg`

模块关闭复测组（20:40–20:43）：

- 拍摄中日志：`device-artifacts/20261210-2040-module-off/module-off-2041.log`
- 补抓保存后日志：`device-artifacts/20261210-2040-module-off/module-off-2041-postsave.log`
- 界面结构：`device-artifacts/20261210-2040-module-off/window-front2.xml`
- 样张：`device-artifacts/20261210-2040-module-off/IMG20261210204110.jpg`
- 样张：`device-artifacts/20261210-2040-module-off/IMG20261210204113.jpg`

### 2.2 模块完全关闭复测

复测时保持以下条件：

- 模块总开关：`persist.omnicam.off=all`。
- 原生总开关：`persist.omnicam.nativeoff=none`。
- 前置照片模式：美颜关闭、滤镜关闭、实况照片关闭。
- 两次拍摄均没有执行 `FrontSelfieSkin`、`FillLight` 或其他模块后处理。

| 样张 | 最终大小 | 实际尺寸 | 保存结果 |
| --- | ---: | --- | --- |
| `IMG20261210204110.jpg` | 11,368,910 B | `4928x6560` | 完整 |
| `IMG20261210204113.jpg` | 11,415,780 B | `4928x6560` | 完整 |

两张样张的验证结果：

- `tools/complete_check.py`：2/2 PASS。
- `tools/mpf_check.py`：2/2 正常。
- 主图：`4928x6560`。
- 增益图：`2464x3280`。
- ICC：548 B，Display P3。
- XMP、Ultra HDR 增益图、MPF 和 JPEG 尾部数据完整。
- EXIF 方向：1。

SHA256：

```text
IMG20261210204110.jpg
B4DE53DCC0854735FF9082602ED2116E10BA044627F951BA90277FD7EEFA450B

IMG20261210204113.jpg
1F36BC9A261343F7A062F284FFCF41D1D9CE81C1D9FAB0C5F9A66D61B1BA6E5E
```

第二张先出现约 2,649,132 B 的快速 JPEG；原厂 APS 在 `20:43:16.055` 将 11,415,780 B 的全尺寸文件重命名覆盖到同一路径，最终文件完整。日志中的 `renameSuccess: true` 与本地校验一致。

### 2.3 关键参数对照

| 项目 | 模块关闭 | 模块开启 |
| --- | --- | --- |
| 模式 | `common` 照片模式 | `common` 照片模式 |
| 镜头 | `lens_facing=0`，前置 | `lens_facing=0`，前置 |
| 实际输出尺寸 | `4928x6560` | `4928x6560` |
| `full_qbc_out_size_type` | `0` | `0` |
| 曝光参数 | `preCaptureEVList` 为 `-1760` | `input_ev_list` 为 `-1980` |
| APS 算法链 | `ALGO_HYBRIDRAW_DAYTIME`、`featureType=63`、8 帧 | 故障旧包为 `ALGO_HYBRIDRAW_DAYTIME_2DOL`、`featureType=61`、5 帧；修复后恢复为 63/8 帧 |
| `FrontSelfieSkin` | 没有执行 | 执行并重写 JPEG |
| AI 补光 | `FillLight: ai fill light skipped (persist.omnicam.off)` | `FillLight: still fill off` |

补充说明：

- 日志中的 `-1760` 和 `-1980` 来自不同阶段的字段，不能当作严格同一个变量直接比较；但两组曝光确实存在差异，后续应在固定 AE 或锁定曝光下复测。
- 故障不在 AI 人脸补光或 `FrontSelfieSkin`，而在 25MP 解锁配置对 APS 节点条件的误放宽。
- `4928x6560` 实际约为 32.3MP。界面上的“25MP”名称和最终 JPEG 像素数不是同一个概念，排查尺寸时以日志和 EXIF 的实际尺寸为准。

### 2.4 模块后处理日志

模块开启组的两张照片都进入了 `FrontSelfieSkin`：

```text
FrontSelfieSkin: corrected IMG20261210175508.jpg, Cr 150.18 -> 142.59
FrontSelfieSkin: corrected IMG20261210175626.jpg, Cr 150.33 -> 142.63
```

旧测试包日志只有 `Cr`，没有 `Cb +`，说明这两张样张使用的是旧版修正逻辑。当前源码文件修改时间为 2026-12-10 18:08:54，而测试 APK 和模块包生成时间约为 17:25，不能把旧包结果直接当成当前源码结果。

## 三、脸部像素统计

统计区域为程序化检测到的最大人脸中央区域，使用 BT.601 的 `Cb/Cr` 和 LAB 颜色空间。数值只用于本地分析，不加载图片预览。

模块关闭的正常样张：

| 文件 | R/G/B | Cb | Cr | LAB a | LAB b | `b>140` |
| --- | --- | --- | --- | --- | --- | --- |
| `IMG20261210152630.jpg` | 213/161/152 | 114.17 | 154.49 | 146.24 | 140.30 | 52.74% |
| `IMG20261210152634.jpg` | 209/159/153 | 116.25 | 152.89 | 145.70 | 138.21 | 24.93% |
| `IMG20261210204110.jpg` | 174.17/129.69/117.09 | 113.68 | 150.76 | 143.49 | 141.55 | 65.70% |
| `IMG20261210204113.jpg` | 174.95/130.37/116.90 | 113.22 | 150.87 | 143.40 | 142.06 | 68.40% |

模块开启后的旧包样张：

| 文件 | R/G/B | Cb | Cr | LAB a | LAB b | `b>140` |
| --- | --- | --- | --- | --- | --- | --- |
| `IMG20261210175508.jpg` | 167/134/108 | 108.91 | 146.05 | 137.04 | 146.59 | 76.01% |
| `IMG20261210175626.jpg` | 167/134/108 | 108.92 | 146.00 | 136.97 | 146.59 | 76.35% |

人像模式参考样张：

| 文件 | R/G/B | Cb | Cr | LAB a | LAB b | `b>140` |
| --- | --- | --- | --- | --- | --- | --- |
| `IMG20261210152341.jpg` | 149/119/111 | 118.77 | 143.26 | 138.73 | 136.53 | 6.79% |

### 3.1 数据解释

模块关闭的普通照片模式数值偏暖，但用户肉眼确认成片正常：

- `Cr` 约为 152.9–154.5，高于人像模式的 143.3。
- `LAB a` 约为 145.7–146.2，高于人像模式的 138.7。
- 20:40 复测两张的中央脸部 `Cr` 为 150.76–150.87，`LAB a` 为 143.40–143.49；全脸肤色 `Cr` 均值约 148.3–148.6，`Cr>=150` 约占 55%，两张结果高度一致。
- 这些数值说明原厂照片模式比人像模式更暖，但用户已经确认观感正常。不能继续用固定 `Cr` 阈值强行纠红，否则会把正常的相机色彩当成故障。
- 因此修复策略改为默认保持原厂 JPEG，不再自动运行 `FrontSelfieSkin`。只有显式设置 `persist.omnicam.selfieskin=1` 时才允许实验性重写。

模块开启后的旧包出现了另一个问题：

- `Cr` 被压到约 146，但 `Cb` 同时降到约 108.9。
- `LAB b` 反而升到约 146.6，说明黄色、绿色方向的偏色明显增强。
- 这就是从红色变成黄绿、发青，并伴随局部残红的原因。

当前实验源码会同时压缩 `Cr` 并抬升 `Cb`。用模块关闭样张模拟该算法，结果接近人像模式：

| 样张 | 模拟后 Cr | 模拟后 Cb |
| --- | --- | --- |
| `IMG20261210152630.jpg` | 约 145.24 | 约 118.97 |
| `IMG20261210152634.jpg` | 约 144.21 | 约 120.37 |

这只能说明实验算法能够移动数值，不能说明移动后的观感更正确。用户已确认原厂样张正常，所以稳定版本默认不执行这项改写，也不应继续盲目加强压缩。

模块开启后的偏色还需要与正常原厂暖肤色分开排查：

- 本次模块关闭样张是 Display P3 文件，带 548 B ICC；数值偏暖但观感正常。
- `FrontSelfieSkin` 解码为 sRGB 并重新编码。`JpegFile` 当前会跳过原图 ICC，避免把 P3 剖面错误套到 sRGB 像素上；后续测试仍需确认生成文件没有残留或错配的 ICC。
- 如果实验开关重新启用，相册显示差异需要与正常原厂暖肤色分开判断，不能仅凭 `Cr` 阈值认定故障。

### 3.2 FaceAWB 对照

本次模块关闭复测的两张照片都记录了相同的原厂 FaceAWB 参数：

| 时间 | `current_ctemp` | `output_ctemp` | `faceawb_weight` | `face_cct` | `face_awb_gain R/B` | `global_awb_gain R/B` |
| --- | ---: | ---: | ---: | ---: | --- | --- |
| 20:41:12.750 | 5445 | 5884 | 0.55 | 6462.66 | 1.988835 / 1.378019 | 1.945050 / 1.405935 |
| 20:43:15.819 | 5445 | 5884 | 0.55 | 6505.21 | 1.995793 / 1.378509 | 1.948980 / 1.406919 |

此前相对中性的 `IMG20261210203407.jpg` 日志则是 `current_ctemp=5353`、`output_ctemp=6100`、`faceawb_weight=0.35`、`face_cct=8940`。

`faceawb_weight=0.55`、`output_ctemp=5884` 与本次稳定红黄偏色存在明显相关性，但当前只有日志相关性，不能仅凭这一项认定唯一根因。下一步应在固定曝光、固定构图和固定光线下，分别记录普通照片模式与人像模式的 FaceAWB 参数，确认差异是否能够重复。

### 3.3 延迟保存与资源告警

两张最终文件均完整，但保存链路存在需要继续验证的异常：

- 第一张在 `20:41:13.118` 完成全尺寸重命名。
- 第二张先保存快速 JPEG，直到 `20:43:16.055` 才完成全尺寸重命名。
- `20:41:21.149` 出现 `APSCaptureManager::onDeferUnitTimeOut() timer don't have procParams`。
- `20:43:24.515` 再次出现同类超时日志。
- 完整补抓日志中累计匹配到 3,232 条 `A resource failed to call close` 和 6,500 条 `A resource failed to call HardwareBuffer.close`，进程均为 `com.oplus.camera`。拍摄中日志与补抓日志有重叠，不能把两者相加。

这些告警在模块完全关闭时仍然大量出现，说明不是由本次 `FrontSelfieSkin` 后处理直接产生。由于最终成片未损坏，暂不把它们认定为当前偏色的直接原因；但资源未关闭和延迟任务超时会影响长时间拍摄、连续拍摄和内存稳定性，必须纳入后续稳定性审计。

## 四、偏色变化过程

“刚打开时先红，随后慢慢变青”与相机的保存流程一致：

1. 相机先显示或写入快速 JPEG、旧缩略图或预览结果。
2. APS 完成全尺寸处理后，再把最终 JPEG 写到同一路径。
3. 模块的 `FrontSelfieSkin` 在最终文件上重写颜色。
4. 如果旧算法只压低 `Cr` 而不修正 `Cb`，显示就会从原厂红偏逐渐变成黄绿、发青。

日志中出现的 `changed while correcting` 表示相机在模块处理期间又写入了新的全尺寸文件，模块随后重试并处理最终文件。这属于正常的延迟保存竞态，但不能掩盖颜色算法本身的问题。

## 五、当前代码状态

关键文件：

- `app/src/main/java/local/jiege/hook/selfie/FrontSelfieSkin.java`
- `tools/selfie_skin_audit.py`

`FrontSelfieSkin` 修复后的行为：

- 只处理前置、`common` 照片模式的 JPEG。
- 默认关闭；升级脚本会把旧默认的 `persist.omnicam.selfieskin=1` 迁移为 `0`，之后显式设为 `1` 才启用。
- 使用软肤色掩膜，保留亮度和肤色内部相对差异。
- 显式启用时，同时向中性方向收缩 `Cr` 并抬升过低的 `Cb`。
- 记录 `Cr` 和 `Cb` 修正量。
- 保留原图 HDR gain map，避免相册显示亮度变暗；该增益图在当前前置样张中主要承载亮度信息。
- 限制最大像素数和解码内存，并隔离 `OutOfMemoryError`。
- 单线程队列最多保留 4 个待处理重写任务，连拍时丢弃过时任务，避免堆积多张 32MP 位图。

当前已知时间差：

- 17:25 生成旧测试 APK/模块包。
- 17:55–17:56 拍摄旧包对照样张。
- 18:08:54 才完成当前 `FrontSelfieSkin` 源码修改。

因此，旧包样张不能代表当前源码。当前源码现已完成 Java 编译、离线测试、lint 和 Shell 语法检查。

### 5.1 2026-12-10 最终真机回归

25MP 解锁配置修复并推送到 PKJ110 后，真机结果如下：

- 前置普通照片模式连续 4 张全部使用 `ALGO_HYBRIDRAW_DAYTIME`、`featureType=63`、8 帧。
- 4 张保存日志均为 `renameSuccess: true`，用户确认颜色正常。
- 后摄 25MP 随后复测正常，用户确认仍可正常输出。
- 修复文件只改变 `ALGO_HYBRIDRAW_DAYTIME_2DOL.condition` 的前置门槛，没有替换 `algoResult`。
- 修复文件 SHA256：`14689D872A084831D5A6370CB19A740177C63F76B25049020B0F68A584701008`。

已加入打包前自动回归检查：

- `tools/check_pkj110_25mp_config.py` 校验 46 个算法节点完整。
- 校验 `ALGO_HYBRIDRAW_DAYTIME_2DOL.condition` 与 `pop_decision.json` 完全一致。
- 校验两个分支都保留 `turboRawNightLimiter` 和 `isSupportHR2Dol`。
- 校验 `algoResult` 仍包含后摄 25MP 所需的 `APS_FEATURE_HYBRIDRAW_IZOOM_2EXP_QBC` 和 `APS_FEATURE_HYBRIDRAW_2EXP_FULL_QBC`。
- `build.ps1` 在开始编译前执行该检查，`tools/zip_module.py` 在最终打包时再次执行，避免回归配置进入稳定包。

## 六、修复与验证顺序

1. 已使用当前源码完成 Java 编译：

   ```powershell
   .\gradlew.bat :app:compileDebugJavaWithJavac --console=plain
   ```

2. 已运行离线测试：

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\offline_tests\run.ps1
   ```

3. 已运行 lint：

   ```powershell
   .\gradlew.bat :app:lintDebug --console=plain
   ```

4. 用当前源码重新生成稳定包，不要继续使用 20:52 之前生成的旧包。
5. 在同一光线、同一距离、同一美颜设置下，前置照片模式连续拍 3–5 张，并保留日志。
6. 确认前置日志使用 `featureType=63`、8 帧，后摄 25MP 仍正常。
7. 确认默认路径不执行 `FrontSelfieSkin: corrected`，原厂 JPEG 不被模块重编码。
8. 以肉眼观感作为颜色是否正常的最终判据。程序统计只用于发现文件差异，不再用固定 `Cr`、`Cb` 或 LAB 阈值自动判定偏色。
9. 同时回归前置 POP 连续自拍，确认没有重新出现卡死、快门只能按一次或预览冻结。

## 七、稳定性与内存审计待办

以下高风险点仍需在最终稳定包前完成复核：

- `PopStillFisheye`：整图解码和鱼眼缓冲区需要尺寸、内存预检及 OOM 隔离。
- `TiltShiftSave`：无界单线程队列，30MP 上限对 32.3MP 前置成片偏低。
- `NaturalSoftenSave`：无界单线程队列，同样需要提高尺寸上限并做内存预算。
- `FrontSelfieSkin`：当前仍是单线程执行器，连拍时应限制等待队列或丢弃过时任务。
- `FillLightBake`：完整解码、处理和重编码需要尺寸预检及 OOM 隔离。
- `ShutterCount`、`BatchWatermark`：需要检查静态集合、静态队列和 Activity 生命周期是否长期持有引用。

## 八、注意事项

- 当前工作区包含大量用户未提交改动，禁止执行 `git reset --hard`、`git checkout --`、清理或其他破坏性操作。
- 不要删除已有的 POP 前置修复：
  - `PopFrontCapturePath`
  - `PopFrontDeferGuard`
- `PopApsTailDiagnostics`、`PopDeferDiagnostics`、`PopFrontDeferGuard` 是默认关闭的诊断代码，不要误开启。
- 所有日志只做定向检索，不直接读取整份大日志或输出大段原文。
- 图片和文件只读取地址、大小、元数据、文本或程序化像素统计，不加载原图预览。
