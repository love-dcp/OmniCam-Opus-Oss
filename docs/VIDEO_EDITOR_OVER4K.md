# 相册视频编辑器拒绝「片门全开」视频（格式不支持）

> 结论先行：**相册自己有一条「长边 > 3840 就不给编辑」的门**，片门全开录的是 3072×4096，长边 4096 正好踩线。
> 门的开关是 `TranscodingManager` 上的一个布尔字段，只有检测视频时读它一次。
> `VideoEditorOver4k` 在每次检测前把它清掉，超 4K 因此走原厂本来就有的「降规格」分支。
> 第二个钩子再把导出尺寸从 2160×2880 改回片段自己的 3072×4096。
>
> 移植自 OmniCam Muse（r234 开门 / r236 原尺寸导出 / r238 收尾），符号在本仓库
> `assets/symbols.json` 里早就带过来了，缺的只是 Java 与入口调用。
> **状态：3.1.68 / 594 在 PKJ110 + 相册 17.24.84 上实机验证通过。**

## 1. 症状与复现

专业视频 → 片门全开录一段 → 相册点开 → 点铅笔 → 编辑器闪一下就退，提示「格式不支持」。
落点是 `EditorIntroActivity` 的 `create_timeline_failed`，Toast 文案为资源
`videoeditor_notif_not_supported`。

Muse 侧做过的对照实验（同一台机、每段只改一个变量）已经排除掉画幅、帧率、tier/profile、HDR
和「容器里写的宽高」：

| 文件 | 规格 | 能编辑 |
|---|---|---|
| 1080p60 SDR | 1920×1080，L4.1，tier=1 | ✅ |
| 4K60 SDR | 3840×2160（coded 2176），L5.1，tier=1 | ✅ |
| 4:3 720×540（录屏） | 720×540 | ✅ |
| OG 60fps Log | 4096×3072，Main10，H L6.0，HLG | ❌ |
| OG 60fps SDR | 4096×3072，L6.0，tier=1 | ❌ |
| OG 30fps SDR | 4096×3072，tier=0，L6.0 | ❌ |
| 4K60 只把容器标成 4096×3072 | 实际 3840×2160 | ✅ |
| OG30 只把容器标成 3840×2160 | 实际 4096×3072 | ❌ |

判定读的是**码流真实尺寸**，条件只有一条 `max(w, h) > 3840`。决定性日志：

```
E TranscodingManager: [detectTranscodeInfo] unsupported over 4K video:
    NvsFileInfo{mSize=3072x4096, mFps=30.001097, mCodecMimeType='video/hevc'}
```

## 2. 修法

`app/src/main/java/local/jiege/hook/gallery/VideoEditorOver4k.java`，两个钩子：

**其一，开门。** `VideoTranscode.detect`（检测主体的 `i(List, ?, ?, Function0) -> List`）进入前，
从检测器实例里**按类型**扫出 `TranscodingManager` 实例（不认字段名），把它的布尔字段
`VideoTranscode.limit` 置 false。全 dex 只有两处引用这个字段（初始化时写、检测时读），摘掉不牵动别的行为。
之后 4096×3072 走的是 3840 宽 4K 也在走的「降规格」分支，源尺寸/帧率/时长都还是真的，时间线几何不变。

**其二，保住尺寸。** 编辑器算工作副本和导出尺寸都走 `VideoResolution.target(Size, ?, String, boolean, Size)`。
4:3 源按「4K cap 套短边」被算成 2160×2880，所以导出永远大不了。after 钩子扫一遍入参里**所有 Size**，
取长边落在 (3840, 4096] 的那个，在 `key` 以 `4K` 开头且与返回值不同时把返回值换成它 —— 这正是原厂
`od20.a()` 在 `feature_is_support_camera_opengate` 为真时会做的事，只是那道门常年关着。

单测/关掉：`setprop persist.omnicam.off videoedit`，然后 force-stop 相册。两条钩子各自 `Log.guard`。

## 3. 符号（已在 `assets/symbols.json`，无需新增）

| id | 指纹 |
|---|---|
| `VideoTranscode` | class，串 `[loadScaleAndSaveBitmap] both uri and filePath are null or empty` |
| `VideoTranscode.limit` | `@VideoTranscode` 里唯一的 `boolean` 字段 |
| `VideoTranscodeDetector` | class，串 `limitTo4k, transformChannel is null` |
| `VideoTranscode.detect` | `@VideoTranscodeDetector` 里 `(List, ?, ?, Function0) -> List` |
| `VideoResolution.target` | `static`，`(Size, ?, String, boolean, Size) -> Size`，方法内串 `feature_is_support_camera_opengate` |

`VideoResolution.target` 不给 `in`：`feature_is_support_camera_opengate` 在相册里跨两个 dex，
靠「参数表 + 方法内串」唯一命中，比拿 `ResolutionUtil` 当类指纹稳。

## 4. 实机验证（2026-12-02 14:53，3.1.68 / 594）

设备 PKJ110，相册 **17.24.84**（比 Muse 验证时的 17.10.41 新），18 个 dex。
三条 OG 视频在媒体库里都是 3072×4096（`content query` 的 width/height 与 tkhd 一致）。

```bash
adb install -r module/omnicam-muse-Opus-3.1.68.apk
adb shell am force-stop com.coloros.gallery3d
adb shell "logcat -G 16M; logcat -c"
adb shell "am start -n com.coloros.gallery3d/com.oplus.gallery.videoeditorpage.video.app.EditorIntroActivity \
  -a android.intent.action.VIEW -d content://media/external/video/media/1000290312 -t video/mp4"
```

日志（14:53:43 ~ 14:53:47，片段 `VID20261202143827.mp4`，4 秒）：

```
Symbols: gallery: 73 resolved, 0 missing, 0 optional (cache, 9 ms)
VideoEditorOver4k: detect pass over 1 item(s), over-4K limit true
VideoEditorOver4k: resolution 1080x1440 from 3072x4096 key=1080p flag=false
VideoEditorOver4k: resolution 2160x2880 from 1080x1440/3072x4096 key=4K flag=true
VideoEditorOver4k: open-gate clip keeps its size: 2160x2880 -> 3072x4096
```

| 判据 | 结果 |
|---|---|
| 5 条 `VideoTranscode*` / `VideoResolution*` 全命中 | ✅ `0 missing` |
| `detect pass ... over-4K limit true` | ✅ 门确实开着，说明钩子打在真方法上 |
| `unsupported over 4K video` | ✅ 全日志 **0 次** |
| `not_supported` / `create_timeline_failed` | ✅ 0 次 |
| 焦点 | ✅ `EditorIntroActivity` → `EditorActivity`，编辑器界面出来（画面、`00:00 / 00:04`、风格栏、完成按钮） |
| 导出尺寸 | ✅ 钩子日志 `2160x2880 -> 3072x4096`（`key=4K`、`flag=true`），与 Muse 实机 `Compile video with size=3072x4096` 同形；端到端导出未在 Opus 上重做 |
| 1080p / 4K 回归 | ⬜ 未测。它们长边 ≤ 3840，本来就到不了那道门 |

`am start` 会打一段 `SecurityException` 栈 —— 那是 URI 授权检查噪声，不影响拉起。

## 5. 别拿「已导出的成片」当测试对象

第二道钩子只认长边落在 **(3840, 4096]** 的 Size。之前导出过的 2160×2880 成片再打开还是
2160×2880，因为它的源真的就这么大 —— 这是正确行为，放大只会平白增加像素。

判据是日志里 `from` 后面那串尺寸：`from 1080x1440/3072x4096` 才是相机原片；
`from 2160x2880/2160x2880` 说明拿到的是旧成片。

## 6. 仍未做的

- 编辑器预览画布仍是 1080×1440（另一档，预览不跟着放大，不影响成片）。
- 导出耗时/码率没做基线对比。
- 1080p60 / 4K60 在 3.1.68 上没重测编辑（逻辑上到不了这道门）。
- 相册升级换版本后指纹若失配，只会打一行 `unavailable`，其它功能不受影响。
