# X9U ColorOS 17.0.2.300 新特性分析

## 分析范围

本文基于以下固件的静态分析结果整理：

```text
G:\ColorOS PMA110_17.0.2.300(CN01).zip
```

重点比较：

- 相册“视频提取实况”的动态时长能力；
- X9U 自带相册调色盘与模块现有 X10 MAX 移植版的差异；
- 对 OmniCam-Opus 模块可借鉴、不可直接移植的部分。

本文只记录结论，不代表相关改动已经合入模块。

## 一、视频导出 6 秒实况

### 1. 功能入口

X9U 的入口不是相机录像模式，而是相册视频编辑器里的“视频提取实况”。

关键开关：

```text
feature_is_support_video_extract_olive
```

菜单只对视频媒体显示，照片项不会出现该入口。

动态时长开关：

```text
feature_is_support_olive_export_dynamic_duration
```

实际启用条件可以展开为：

```java
is_region_cn &&
(
    debug.gallery.olive_export_dynamic_duration ||
    机型白名单命中
)
```

其中 `is_region_cn` 已确认表示国内区域，不是任意的区域兼容开关。

### 2. 时长与交互

- 动态模式默认约 3 秒。
- 界面最长 6 秒，底层保留约 6.1 秒的舍入余量。
- 动态模式最短可到约 0.3 秒。
- 固定模式为 3 秒，最短约 1 秒。
- 只有动态模式启用三手柄区间选择和独立封面定位。
- 输出帧率取时间线帧率与 60 的较小值。
- 代码路径没有主动丢弃音轨，正常应保留原声音；最终仍需真机确认。

### 3. 导出链路

大致流程如下：

1. Meicam 生成 `video_tmp.mp4` 和 `cover_tmp.jpg`。
2. `OLiveCreator` 把视频流嵌入封面 JPEG。
3. 写入 XMP MotionPhoto 信息和 MPF 数据。
4. 相册按实况照片重新识别成片。

如果嵌入的视频流超过约 300 MB，会拒绝处理。4K 判断包含长边、像素数和时间线条件。

### 4. 模块现状与建议

模块现有 `VideoOliveDuration.java` 主要扩大了导出时长上限，没有实现官方的三手柄、动态区间和独立封面。

建议：

1. X9U 及具备官方能力的相册优先使用官方“视频提取实况”。
2. 不覆盖官方的动态时长条件和编辑器交互。
3. 旧相册不支持该功能时，才保留模块的任意时长补丁作为兼容回退。
4. 不重新实现 Meicam 与 `OLiveCreator` 的私有转码、MPF 写入链路。

## 二、X9U 调色盘版本

### 1. 版本信息

X9U 相册：

```text
com.coloros.gallery3d
17.31.12
versionCode=17031012
```

调色配置：

```text
plugin_color_palette_config.xml
version=2026082003
hdr_support=true
hdr_scheme=local_hdr,ultra_hdr
hdr_edit_scheme=combine,independent
```

核心类结构与模块现有 X10 MAX 移植版基本一致：

- `PaletteColorTable`：模块约 312 行，X9U 约 327 行。
- `PaletteSeekbarColorTable`：模块约 314 行，X9U 约 335 行。

主要变化不是 Hook 入口或类结构，而是滤镜资源、色条数据和 HDR 管线。

### 2. X9U 补上了独立滤镜配方

模块对不少滤镜仍使用通用占位配方，X9U 已经换成独立配方和色条，包括：

```text
F_OPLUS_NIGHT_BLACK_GOLD
F_OPLUS_NIGHT_CYBERPUNK
F_OPLUS_NIGHT_NIGHTCITY
F_OPLUS_NIGHT_TEAL_ORANGE
STYLE_FILTER_TYPE_TOL
STYLE_FILTER_TYPE_CITY
STYLE_FILTER_TYPE_MOUNTAINS
STYLE_FILTER_TYPE_ISLAND
STYLE_FILTER_TYPE_KODAK
F_CYBERPUNK_KITSCH
STYLE_FILTER_TYPE_JZK_MOVIE
STYLE_FILTER_TYPE_MORANDI
STYLE_FILTER_TYPE_VIBE
BASIC_FILTER_TYPE_VIVIDWARM
BASIC_FILTER_TYPE_MONO
```

X9U 已确认的独立色条示例：

| 滤镜 | 色条 |
|---|---|
| VIVIDWARM | `#848484 -> #C7B682 -> #DCBA95` |
| MORANDI | `#848484 -> #63716E -> #60A2A2` |
| NIGHT_BLACK_GOLD | `#848484 -> #A57933 -> #EFC344` |
| NIGHT_TEAL_ORANGE | `#848484 -> #8D98B6 -> #EEDB65` |
| NIGHT_CYBERPUNK | `#848484 -> #46B5BC -> #FF62C0` |
| NIGHT_NIGHTCITY | `#848484 -> #6DB2B6 -> #79EEB4` |
| KODAK | `#848484 -> #A3CDB2 -> #F5A78D` |
| TOL | `#848484 -> #7EA1B5 -> #DAA96C` |
| CITY | `#848484 -> #CD997A -> #6394B1` |
| MOUNTAINS | `#848484 -> #CFAF7E -> #7EC395` |
| ISLAND | `#848484 -> #699EC0 -> #64B6B9` |
| CYBERPUNK | `#848484 -> #B4AE92 -> #E395BC` |
| VIBE | `#E6848484 -> #E665A25D -> #E6D7AB67` |
| JZK | `#E6848484 -> #E6669899 -> #E6E0B185` |

这些色条可以让滑块颜色反映对应 LUT 的冷暖、青橙、黄蓝和胶片倾向。

### 3. 新增 LUT 资源

X9U ODM 中已找到的对应资源：

```text
tone-of-light.cube.rgb.bin
city.cube.rgb.bin
mountains.cube.rgb.bin
island.cube.rgb.bin
kodak.cube.rgb.bin
morandi.cube.rgb.bin
jzk-movie.cube.rgb.bin
cyberpunk-kitsch-3.1.CUBE.rgb.bin
vivid-warm.cube.rgb.bin
mono.cube.rgb.bin
oplus-black-gold.cube.rgb.bin
oplus-cyberpunk.cube.rgb.bin
oplus-nightcity.cube.rgb.bin
oplus-yellow-blue.cube.rgb.bin
```

模块的 `module/payload/meishe_lut` 当前没有打包这批官方 LUT，只能依赖设备 ODM 本身是否提供。

X9U 存在 `VIBE` 的配方和色条，但镜像中没有找到 `vibe.rgba.bin`。因此不能只凭配方和色条就注册 VIBE 调色盘。

### 4. 当前模块的调色盘风险

模块的 `GalleryFilters.hookPaletteTables()` 在缺少调色表时会统一回退到 SDK 的 `default`：

```java
param.setResult(
    XposedHelpers.callStaticMethod(cls, "get", "default")
);
```

后果：

- 所有滤镜都能打开调色盘；
- 缺少专属资源的滤镜仍绘制统一默认色条；
- 色条与实际 LUT 风格不一致；
- 产生“支持调色盘”的视觉错觉。

建议改为注册表驱动，并满足以下三项才开放调色入口：

1. 有真实滤镜配方；
2. 有对应色条；
3. 有可用 LUT 资源。

缺任何一项都关闭入口，不再返回通用 `default`。

### 5. HDR 是更值得借鉴的部分

X9U 没有新增独立 HDR 调色 LUT。现有 `HDR/SC16Lut0..8` 和 `SDR/SC16Lut0..8` 已与模块版本做 SHA-256 校验，内容一致。

X9U 的主要改进在调色处理管线：

- 完整传递 `hdr.transform.data`；
- 复制并正确传递 Gainmap 纹理；
- 支持 Local HDR 和 Ultra HDR；
- 保留纹理格式和色彩空间；
- 编辑器会话内复用 IPU 处理单元；
- 缓存并释放人像 mask；
- 输入尺寸修正为偶数；
- 参数未变化时直接透传纹理；
- GPU 纹理路径失败后回退 Bitmap；
- 退出编辑时释放 IPU、mask、临时纹理和配置。

这部分很可能也是 X9U 调色拖动更稳定、反复编辑时内存增长更少的原因。模块应优先借鉴这种资源管理和生命周期处理，而不是只复制颜色常量。

## 三、建议吸收与避免直接移植

### 建议吸收

1. 引入能力注册表，按“滤镜配方、色条、LUT”三项校验。
2. 移除 `default` 色条兜底，缺失资源时关闭调色入口。
3. 导入经过验证的 X9U 独立滤镜配方和色条。
4. 为 LUT 增加设备能力和文件存在性检查。
5. 借鉴 HDR Gainmap、纹理格式、IPU 会话复用和资源释放逻辑。
6. 新固件优先使用官方视频提取实况，旧固件才启用模块时长补丁。

### 不建议直接移植

1. 不整体替换 X9U 相册 SDK 或调色管理类。核心结构相近，但私有字段、资源和版本依赖较多。
2. 不在缺少 `vibe.rgba.bin` 时启用 VIBE。
3. 不重写 `OLiveCreator` 和 Meicam 私有转码链路。
4. 不为适配 X9U 丢掉模块现有兼容修复，包括 `src.image` 旋转、输入替换、输出几何修正、P010、HDR Gainmap、色域与纹理格式、写回保护、重复 tone 防护，以及 X8U 的 BasicTone 和 `LMTPhotoLut*` 映射。

## 四、建议实施顺序

1. 修正调色盘注册逻辑，杜绝无资源滤镜显示调色入口。
2. 补齐并验证 X9U 滤镜配方、色条和 LUT。
3. 将视频提取实况改为“新固件官方优先、旧固件补丁回退”。
4. 分阶段迁移 HDR 管线和资源释放优化。
5. 每完成一项都做真机回归和性能、内存检查。

## 五、真机验证清单

### 视频提取实况

- 菜单只在视频项出现；
- 0.3 秒、3 秒和 6 秒输出；
- 三手柄区间和独立封面位置；
- SDR、HDR、4K、60fps；
- 是否保留原音轨；
- 超过 300 MB 时的失败提示和回退；
- 重新打开成片并再次编辑。

### 调色盘

- 三项资源不完整的滤镜不显示调色入口；
- VIBE 在资源缺失设备上不显示；
- SDR、Local HDR、Ultra HDR；
- 人像 mask、旋转照片和重新编辑；
- 连续拖动时是否卡顿或持续增长内存。

## 六、已实施记录（2026-12-11）

### 视频导出 6 秒实况

- 相册进程安装时先检测官方 `OtherSystemStorage` 能力入口。
- 官方入口存在时，把
  `feature_is_support_video_extract_olive` 和
  `feature_is_support_olive_export_dynamic_duration`
  两个开关固定为 true，让官方三手柄 UI 和导出链路自行生效。
- 同时把官方 `OliveSaveSpec.b()` 的动态时长判断固定为 true；
  该判断不走 `OtherSystemStorage.h`，漏掉它会让 UI 仍显示 3 秒上限。
- 官方入口存在时不安装旧的任意时长编辑器补丁，避免模块文案和时长限制覆盖官方行为。
- 官方入口不存在时保留原来的旧相册回退补丁。
- 新增总开关 `persist.omnicam.oliveextract`，默认 `1`；设为 `0` 时两个方案都不安装。
- 3.6.11 追加修复（真机验证通过）：相册 17.24.84 上
  `OtherSystemStorage.j()` 对 `video_editor_olive_save_max_duration`
  硬编码返回 3，导致 6 秒文案模板仍拼出"3s"；现已钩住该整型派发，对该键直接返回 6。
- 同版本修复实际可调范围：`VideoOliveCoverView` 构造函数在动态模式下仍硬编码
  3000ms 上限（手势与导出都受它约束）；现已在其构造后把 g/h/i/o/p 五个时长字段
  统一拉伸到 6000/3000ms，手柄与导出走官方 0.3–6 秒逻辑。

### X9U 调色盘色条

- 新增 13 组经过核对的 X9U 色条，按 LUT 文件名注册。
- VIBE 缺少本机 LUT，继续不注册；MONO 没有 X9U 独立色条，也不注册。
- 只覆盖 `PaletteSeekbarColorTable`；`PaletteColorTable` 的独立配方本次不改动。
- 只有设备在 `/odm/etc/camera/meishe_lut/` 或 `/odm/etc/camera/filters_lut/`
  下找到对应 LUT，并且 SDK 当前返回空值或 `RECIPE_NONE` 行时才替换。
- 新增总开关 `persist.omnicam.x9useekbar`，默认 `1`；设为 `0` 时恢复 SDK 原始色条。

### 有意偏离原建议的地方

- 暂不移除模块滤镜的 `default` 色条兜底。2026-12-07 真机已经确认该兜底能让模块滤镜
  正常打开调色盘，直接移除会造成现有功能回退。后续引入完整“配方、色条、LUT”三项
  能力注册表后，再一起迁移到关闭兜底的策略。

### 2026-12-11 晚：色条替换疑似不生效的排查

- 现象：用户报告相册调色盘“跟原来一样”。当天 17:36–17:37 的相册会话日志显示
  `persist.omnicam.off=all` 仍在（该时段总开关尚未被 3.6.12 自动清除），所有相册钩子
  被跳过，调色盘自然走 SDK 原始灰色占位条；17:40 之后的新会话总开关已清空。
- 反编译核对（gallery 17.24.84 + SDK）：色条链路为
  `FilterVM.H()/FilterVM$e` 构建 `jib`（`c` = 当前滤镜 type，即 LUT 文件名）
  → `ColorPaletteEditSection` 的 `INIT_DATA` 分支 → `x6x.a(jib.c)`
  → `PaletteSeekbarColorTable.get(key)`。键名与 `X9uSeekbarColors` 的注册表一致，
  且 13 个键在 `PaletteColorTable` 中也全部存在（映射到 `PLACEHOLDER_RECIPE`），
  不会出现 seekbar 行误入 color 表的类型错配。
- 发现的隐患：`hookPaletteTables` 原先对 `PaletteColorTable` 也套用
  `X9uSeekbarColors.rowFor`（seekbar 行类型），一旦未来某个键缺失于 color 表且
  查询返回 null，就会把错误类型塞给 `f5x.a()`。已改为只对
  `PaletteSeekbarColorTable` 做 X9U 替换，`PaletteColorTable` 仅保留模块滤镜
  的 `default` 兜底。
- 新增诊断：`GalleryFilters` 会把相册实际查询过的 seek-bar key（前 50 个去重）
  连同 SDK 返回状态（null / RECIPE_NONE / 已有行）打进日志
  （`seek-bar query: <key> -> <状态>`），命中替换时仍打
  `X9uSeekbarColors: X9U seek-bar colours applied: <key>`。
- 状态：3.6.13 诊断包已打包（`module/omnicam-opus-stable-3.6.13.zip`），
  待真机安装后打开官方滤镜（如菲林/柯达）调色盘，用上述两条日志判定
  键名、SDK 返回与替换是否命中。
- 2026-12-12 追加：X9U 独立配方层 `PaletteColorTable` 曾在 3.6.14 临时迁移，
  真机确认当前相册路径没有调用目标键，已回退。完整调研、坑点和保留文件见
  `docs/X9U-PALETTE-RECIPE-RESEARCH-2026-12-12.md`。

### 待真机验证

- 已验证（2026-12-11，3.6.11）：实况导出界面显示 6 秒，导出正常。
- 视频项菜单出现官方“视频提取实况”，且三手柄显示 0.3 秒、3 秒和 6 秒。
- 分别导出 0.3 秒、3 秒和 6 秒实况，确认时长、音轨和封面正确。
- 打开 X9U 色条对应的官方滤镜调色盘，确认滑块颜色不再是通用灰色占位条。
- 打开模块自有滤镜调色盘，确认原 `default` 兜底仍然可用。
- `persist.omnicam.oliveextract=0` 和 `persist.omnicam.x9useekbar=0`
  分别关闭对应新功能，且不影响其他调色盘入口。

