# 真实颗粒：Muse test245 与本仓库的链路对照

对照对象：工作区 `MUSE-X8U-V4-test245-KSU.zip` 内的 `MUSE-X8U-V2.apk`
（包名 `local.jiege.camera`，versionName `MUSE X8U V4-test245`，versionCode 683）。
其设置页文案为「真实颗粒 / 胶片银盐颗粒、色彩、尺度与实况 HDR」，实现类为
`local.jiege.hook.grain.*`（GrainCapture178 / GrainCore178 / GrainConfig178 / GrainModes180 / GrainSettings178）。

## 1. Muse 的链路：保存后解码像素、加噪、重编码

### 1.1 挂载点（三个 hook，全在保存链路）

`GrainCapture178.install(ClassLoader)`：

| hook | 目标 | 作用 |
|---|---|---|
| `$1` before | `com.oplus.camera.jni.FormatConverter.getDataFromHardwareBuffer` | 拿到成片 `HardwareBuffer`，读 `getFormat/getWidth/getHeight`、`isClosed`，反射取回 JPEG 字节后调 `process` |
| `$2` before/after | `File.renameTo` | 用 ThreadLocal 记「当前成片标题」（`JpegSave139.activeTitle()` / `CaptureStore139.title()`），把临时文件名与拍摄标题对齐 |
| `$3` before | 延迟落盘路径 | 匹配 `.muse-grain178-*.tmp`，命中后补做一次处理 |

仍有一个前置判断：`GrainConfig178.eligible()`（enabled、filterOnly、当前模式是否 `normal/origin/无/标准`），
以及 `GrRollbackAudit209.grain()` 审计。JPEG 里已带 `MUSE_GRAIN178` 标记则跳过，防重复。

### 1.2 处理流程

`process()` → 写临时文件 → `GlassNative172.open/call` → `render()`：

```
BitmapFactory.decodeByteArray(ARGB_8888, 按 Runtime.maxMemory 决定是否降采样)
  → ShadowCore183.apply(bitmap, shadow)      // 同作者的阴影提亮，可与颗粒同时生效
  → GrainCore178.apply(bitmap, sigma, chroma, size, shadowBoost, seed)
  → Bitmap.compress(JPEG, quality)
  → JpegExif139.replaceImage(原JPEG, 新JPEG)  // 把原 EXIF/APP 段贴回
```

分块：每块 `min(64, 131072 / width)` 行，`getPixels` / `setPixels` 逐块进出，避免一次性占满全图。

### 1.3 颗粒算法（GrainCore178）

- **噪声源**：`NORMAL[2048]` 高斯量化表（`Random(seed).nextGaussian()` 生成，±256 归一）；
  三个 `Field` 二维值噪声（黄金分割 splitmix 种子 `0x9e3779b97f4a7c15`，逐行推进相位 + 梯度插值，
  `step` 随 size 变化）。
- **亮度分量**：`dY = (0.54·白噪A + 0.78·粗场 + 0.30·白噪B) × scene × sigma/256`
- **色度分量**：`dCr = 中频场 × 幅度 × chroma`，`dCb = 高频场 × 幅度 × chroma`（chroma 默认 0.32）
- **合成**：`R += dY + 1.402·dCr`，`G += dY − 0.344·dCb − 0.714·dCr`，`B += dY + 1.772·dCb`
- **scene**：把图分成 32×32 块、算块均值，行/列双线性插值后作为颗粒幅度掩膜
  —— 颗粒随局部亮度线性变化，暗部天然弱；`shadowBoost` 用来抬暗部。
- **尺度**：`min(W,H)/12` clamp 到 `0.25..3.0` 后乘以 sigma / size，作为三个 Field 的波长。

### 1.4 参数与默认值

`GrainConfig178.defaults()`：`enabled=false`（默认关闭）、`sigma=4.5`（范围 0..6，整数档）、
`size=2.2`（1.0..6.0）、`chroma=0.32`（0..1.2）、`shadowBoost=false`、`filterOnly=false`、
`liveVideo=true`、`preserveLiveHdr181=true`。

配置分两层：`muse_grain178`（本机 SharedPreferences）+ `runtime139_grain178`（模块侧远程下发缓存）。
设置页 `GrainSettings178` 通过 `RuntimeBridge139.call` 走 Bundle 拿 JSON。

### 1.5 覆盖面

- 所有拍摄模式都能加（`filterOnly=false` 时），与滤镜解耦。
- 有实况/视频路径：`GrainLive178` 转 `GlassLive175`，`applyP010` 对 10bit P010 帧做同一套场噪声。
- **没有预览**：只在保存后处理，按快门前看不到强度。

## 2. 本仓库的链路：管线内加，三条实现

| 场景 | 实现 | 域 | 说明 |
|---|---|---|---|
| 大师模式 + 任意滤镜 | `MasterGrain` 写 `KEY_FILTER_GRAIN_AMOUNT/SIZE` 进 APS `aps_algo_filter` 节点（Meishe 原生） | 管线内 | 另有 `TYPE=2`、`HIGHTLIGHT`、`ROUGHNESS`、`COLOR_ENABLE/RATIO`、`MIDTONES`、`SHADOWS` 共 9 参；负 amount 表示「这个滤镜原本没有颗粒也给它加」 |
| 大师模式「标准」 | 补 `aps_algo_filter` 节点 + 空 filter type + film grain 参数 | 管线内 | 节点不带 LUT 跑 |
| 胶片风格（Portra/800T/富士）、哈苏 HNCS | `hncs_grain`（Phocus 4.1.1 CFilmGrainFilter 精确重建，GPU ES3.0） | P010 / HLG 10bit 帧 | 3 个 prime gradient LUT（21³/22³/25³）、3 阶 harmonic 衰减、9-tap USM、tone-dependent gain、HLG/sRGB 线性化 |
| X100VI、黑白 Pan50 | `x100vi_grain` / `monopan_grain`（GPU） | 同上 | 各自独立模型 |

注入点是自研 `soft_light` native 库，直接改 `AHardwareBuffer` 里的 Y 与 UV 平面。

## 3. 差异对照

| 维度 | Muse test245 | 本仓库 |
|---|---|---|
| 时机 | 成片 JPEG 解码后 | 编码前的管线内（P010/HLG） |
| 位深 | 8bit sRGB | 10bit，保 HDR |
| 二次编码 | 有（decode → compress JPEG） | 无 |
| 噪声模型 | 2 白噪 + 3 值噪声场 + 32×32 亮度掩膜 | Phocus：3 阶 harmonic + 频率响应 + USM 调制；Meishe：9 参数胶片颗粒 |
| 预览 | 无 | 有（Meishe 节点在预览生效） |
| 强度档位 | sigma 0..6（整数）、size 1.0..6.0、chroma 0..1.2 | amount/size 0..100（×100 刻度） |
| 覆盖面 | 全模式 + 实况 + 视频 | 大师模式（滤镜/标准/胶片风格） |
| 内存峰值 | 全分辨率 ARGB 约 66MB/张（3244×5132），另加 tile 与编码缓冲 | GPU，无全图 ARGB |
| 可调性 | 远程下发（runtime139） | 本机设置 + 预设随滤镜保存 |

## 4. 结论

**画质上本仓库更好，覆盖面 Muse 更广。**

判据（都可在代码层确证，不依赖观感）：

1. **二次 JPEG 编码**：Muse 在 8bit 已编码图上加噪再压一次，细颗粒正好落在量化高频区，
   压缩后会被抹掉一部分；粗颗粒留下、细颗粒丢失，颗粒分布被改变。本仓库在编码前加，颗粒与信号一起编码。
2. **位深与 HDR**：Muse 解码成 ARGB_8888，10bit/HLG 信息在加噪前就丢了；`preserveLiveHdr181`
   只是对实况视频的补丁，主图仍是 8bit。本仓库在 P010/HLG 帧上做。
3. **噪声模型**：Muse 是「3 个频段 + 块均值掩膜」，能出颗粒感，但没有频率响应匹配与
   银盐团簇（harmonic）结构；Phocus 重建有多阶衰减 + USM 调制 + gamma 1.5/4.0 双模式，
   Meishe 那套也是厂商调校过的胶片颗粒。
4. **无预览**：Muse 拍完才知道强度，且 sigma 只有 0..6 七档；本仓库预览可见、0..100 可调。

Muse 值得借鉴的不是算法，而是**产品面**：与滤镜解耦（任何模式都能加）、参数远程下发、
实况照片/视频路径（`liveVideo`）、以及与阴影提亮联动。这几项我们目前没有对等能力。

## 5. 若要补齐

- 标准模式/非大师模式也想有颗粒：`MasterGrain` 已有「标准」的补节点路径，只需把 UI 从大师模式
  效果栏解耦出来，加一个全局开关。
- 实况照片与视频：需要另做，我们的 `hncs_grain` 目前只处理静态成片的 AHB。
- 不建议照搬 Muse 的「保存后逐像素」：重编码与 8bit 是两个结构性缺点，且全分辨率 Java 循环
  在相机进程内有 OOM 风险（他自己写了内存预算与降级）。

## 6. 注意

`MUSE-X8U-V2.apk` 的包名与我方模块 APK 相同（`local.jiege.camera`）。
**不要为了对比去安装它**：会覆盖 LSPosed 正在读取的模块 APK。
