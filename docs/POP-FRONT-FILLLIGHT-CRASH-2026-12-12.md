# POP 前置闪光灯补光闪退排查与修复（2026-12-12）

## 反馈现象

- 网友反馈：POP 模式前置自拍，打开闪光灯（屏幕）补光会闪退。
- 用户昨晚（2026-12-11 深夜）复现过两次；今天上午光线充足时重试没有复现。
- 另一个反馈：实况拍照第一帧黑屏。昨晚出现过，今天未复现，尚未定位（见文末遗留）。

## 5631.jpg 的定位结论（实况，封面黑屏样张）

`5631.jpg` 即 `/sdcard/DCIM/Camera/IMG20261211225631.jpg`，已拉取到本地
`logs/photos/IMG20261211225631.jpg`。它是 **MotionPhoto 实况**（XMP
`GCamera:MotionPhoto=1`、`OpCamera:OLivePhotoVersion=2`），内嵌 6.4MB MP4
（39 帧，13.44fps，1596×2572，HEVC）与 UltraHDR 封面（GainMap 存在但增益全图
为 1.0，等效中性）。

## 昨晚（5631）vs 今早（IMG20261212072747）实况对比

| 项目 | 昨晚 5631（封面黑） | 今早 072747（正常） |
| --- | --- | --- |
| 模式 | POP（retroCamera，后置） | 照片（common，后置） |
| 闪光灯 | POP 里为 auto（22:56:28 日志 `flash common=off -> retroCamera=auto`） | auto（白天，不触发夜景策略） |
| 封面 EXIF | **EV -7.0**，ISO 80（最低），1/24s，Flash=24（auto+已触发） | EV 0.0，ISO 800，1/50s，Flash=24 |
| 封面均值 | 79（POP 滤镜下整张近黑，相册里就是"封面黑屏"） | 151 |
| 内嵌视频首帧均值 | 114（不黑） | 123（不黑） |
| 视频 fps | **13.44**（39 帧 / 2.9s） | 30.0（85 帧 / 2.8s） |
| 色彩元数据 | 完全一致（colr nclx prim=12 trc=13 matrix=6，无 clli/mdcv） | 同左 |

要点：

1. **封面黑不是视频黑**。视频 39 帧逐帧均值 113.8–117.2，没有任何黑帧；
   黑的是封面（UltraHDR JPEG），EXIF 铁证 EV=-7.0 + ISO 80 + Flash 已触发。
2. 这是**闪光灯夜景策略**的曝光组合（故意压 7 档 + 最低 ISO 等闪光提供
   亮度），但 POP 封面最终没有吃到闪光亮度 —— 封面（79）反而比不受闪光策略
   影响的视频预览链（114）暗得多。闪光灯在 POP 里是 auto，暗光才触发，
   所以昨晚能复现、白天不复现。
3. POP 实况视频只有 13.44fps（照片模式 30fps），说明 POP 的实况录制链路
   本身也明显劣化，与封面同属 POP（模块移植的 retroCamera）管线。

## Muse 的同类先例（XPAN 实况封面暗 2 档，已修）

`E:\OmniCam-Muse-main` 在同一台 PKJ110 上修过结构完全一样的问题：

- 症状：XPAN 实况封面又暗又灰（36/30/23），视频首帧正常（87/97/101）——
  封面与视频是两条曝光通路，封面丢了亮度。
- 修复：`XpanLiveFeature` 全局 hook `CaptureRequest` 的 EV setter，在
  XPAN + 实况时给 `CONTROL_AE_EXPOSURE_COMPENSATION` 加 +2EV
  （`persist.omnicam.xpan.liveev`，默认 660 单位 = 2EV），视频路径由它自己的
  色调表反向抵消，所以只有封面变亮。生效范围按 mode 限定。
- 另两个实况修复：`LivePhotoSdrCover`（实况封面 UltraHDR 与内嵌视频双通路
  渲染不一致，清 `mbUltraHdrEnable` 让封面与视频同走 SDR；当时只覆盖
  common/professional，**没有覆盖 retroCamera**）、`LivePhotoHdrRestore`
  （GR 后 `mbPreviewHdr` 残留导致视频被编成 SDR）。这两个当前 Opus 均未移植。

## POP 封面黑屏的因果链（待真机对照确认）

POP（模块移植的 retroCamera）+ 闪光灯 auto + 暗光 → 官方夜景闪光策略把
封面拍摄压到 EV-7 / ISO 80 → 封面（经 APS 的 POP 管线，含 PopSdrJpegCompat
的 P010→JPEG 兼容层）没有拿到闪光补偿，成品近黑；视频走预览链不受影响。
与补光闪退同属"暗光 + 闪光灯"触发条件。

待确认一步：同样条件（暗光、POP、闪光 auto / on / off）下模块开与关各拍
一张，确认 EV-7 是官方 retroCamera 策略还是模块 POP 端引入；随后按 Muse
XPAN 的思路做封面曝光校正（或在 POP 实况里拦掉夜景闪光策略）。

## "POP 实况首帧黑以前修过"的检索结论

针对 Muse、Aura、Opus 三份仓库做了第二轮完整检索，范围包括当前源码、docs、
git 全分支提交标题/补丁文本、历史 logcat 与 Aura 的 port-x8u 记录。命中的旧问题
有三类，但都不是“POP 实况首帧/封面黑”的独立修复：

| 旧修复 | 表现 | 作用对象 | 与本次的关系 |
| --- | --- | --- | --- |
| `PopSdrJpegCompat` / `ccd_promist_neutral.bin` | POP CCD 胶片**静态成片**黑/偏红 | POP SDR 成片路径 | 用户记忆中的“CCD 成片黑”确实修过；5631 是 UltraHDR 封面，不走该路径 |
| Muse `LivePhotoSdrCover` | 实况封面与内嵌视频色调不一致 | 当时只有 `common`，r413 扩到 `professional`；明确排除 XPAN 和哈苏超清，**没有 retroCamera** | 是实况封面色调/渲染通路问题，不是 EV-7 黑封面修复 |
| Muse XPAN `XpanLiveFeature.liveev` | XPAN 实况封面偏暗约 2 档，视频正常 | XPAN + 实况，hook EV setter | 结构上与本次最像，但作用于 XPAN，不是 POP |

Aura `port-x8u/README.md` §4.28 记录的“POP 非 inst 胶片成片黑/伪彩”也是
**静态成片 P010 直编问题**，不是实况封面。Muse 的 `XPAN_PREVIEW_AND_LIVE.md`
有“实况封面全白”的记录，根因是 `coverFrameNum` 超过实际视频帧数后取帧失败；
那是 XPAN 自建实况的封面异常，也不在 POP 路径上。

因此当前证据链只能支持两个结论：

1. 如果把“第一帧黑”理解为**相册点开后的静态封面黑**，那么 Muse/Opus 里没有
   找到针对 POP 的旧修复；最接近的旧修复是 XPAN liveev。
2. 如果用户记忆的“修过”对应的是**POP CCD 静态成片黑**，那是 `ccd_promist_neutral.bin`
   + `PopSdrJpegCompat`（Opus `4375b55`），与本次实况封面黑是不同触发条件和不同路径。

## 崩溃时间线（logs/modules_2026-12-11.log）

两次崩溃都是同一类异常，GL 渲染线程：

```text
FATAL EXCEPTION: PreviewGLThread
java.lang.NullPointerException: Attempt to invoke virtual method
  'void com.oplus.camera.common.gl.y0.s()' on a null object reference
  at com.oplus.camera.common.gl.n.r0(GLES20Canvas.java:120)
  at fq.b1.dh(CameraPreviewUI.java:866)
  at fq.b1.h1(CameraPreviewUI.java:193)
  at nn.n.E0(PreviewRenderer.java:329)
  at nn.n.onDrawFrame(PreviewRenderer.java:34)
```

- 23:03:06，PID 30836：切到前置，`FillLight: face probe live: first onDraw`
  + `face pill added to PreviewFrameLayout`（模块补光提示胶囊出现，仅是 TextView，
  不参与 GL）。
- 23:03:15，PID 30836：第一次崩溃。
- 23:03:16，相机进程重启（PID 13834），23:03:38 用户把模式切回 POP
  （`ModeStateSplit: flash common=off -> retroCamera=off`），随后
  `MasterPhysVig: bound preview vignette uniforms ...`、
  `LogLut: preview effect process ... canvas=ordinaryEntries=6 ... syntheticEnabled=true`。
- 23:03:42，PID 13834：第二次崩溃，同一栈。

## 中午复现证据（2026-12-12 12:07–12:08）

中午用户再次复现：POP 前置 → 打开实况 → 闪光灯自动打开后立刻闪退。
当天 LSPosed 日志中连续出现两次相同崩溃：

```text
12-12 12:07:24.209 22518 13313 E AndroidRuntime: FATAL EXCEPTION: PreviewGLThread
...
12-12 12:08:08.195 14393 14654 E AndroidRuntime: FATAL EXCEPTION: PreviewGLThread
...
```

崩溃栈与昨晚完全一致：`fq.b1.dh → com.oplus.camera.common.gl.n.r0 → y0.s() on a null object reference`。
更重要的是，当时手机上运行的仍是 3.6.14（昨晚 21:57 打包），而
`InverseMaskGuard` 是当天 07:58 才提交的修复（`a646578`），所以中午这次
仍是在验证“未装修复包”的原始问题，不是修复失效。

同一时段的四张样张元数据也很有价值：

| 样张 | 类型 | 分辨率 | EV | Flash | 判断 |
| --- | --- | --- | ---: | ---: | --- |
| `IMG20261212120716.jpg` | MotionPhoto / OLivePhotoVersion | 5456×8784 | **-5.33** | 16（未触发） | 实况封面暗光的典型证据 |
| `IMG20261212120752.jpg` | MotionPhoto / OLivePhotoVersion | 3076×4096 | 0.0 | 9（已触发） | 第二张实况恢复正常 |
| `IMG20261212120833.jpg` | 静态照片 | 5456×8784 | **-5.33** | 16（未触发） | 仍是官方 POP 暗光策略 |
| `IMG20261212120848.jpg` | 静态照片 | 5456×8784 | **-5.33** | 16（未触发） | 同上 |

这说明中午的“实况第一帧黑”仍然不是视频本身黑，而是实况封面走了官方
POP 的暗光策略，压了 5.33EV 且闪光未触发；随后第二张实况在闪光真正
触发后恢复正常。与昨晚 `5631.jpg` 的 EV-7 证据方向一致，但本次是
5.33EV，说明触发强度随现场光线变化。

## 晚间复现证据（2026-12-13 23:14–23:15，日志包 LSPosed_20261213_231647.zip）

日志已拉到本地 `logs/backup/LSPosed_20261213_231647/`，两张实况样张元数据
保存在 `logs/photos/`（只读元数据，未读图像内容）。

### 闪退

```text
12-13 23:15:40.756 29151 29314 E AndroidRuntime: FATAL EXCEPTION: PreviewGLThread
java.lang.NullPointerException: Attempt to invoke virtual method
  'void com.oplus.camera.common.gl.y0.s()' on a null object reference
  at com.oplus.camera.common.gl.n.r0(GLES20Canvas.java:120)
  at fq.b1.dh(CameraPreviewUI.java:866) ... （与 12-11、12-12 两次完全一致）
```

时间线：23:14:38 相机进程启动（PID 29151，模块钩子全部正常安装，无
`InverseMask` 日志）→ 23:14:44 前置人脸探针出现 → 23:15:02 前置 POP 实况
拍成 → 23:15:35 闪光/手电状态切换 → 23:15:40 补光触发即崩溃。
日志包内 `modules/ricoh_pop_x9u/module.prop` 显示设备仍是 **Opus 3.6.14
(versionCode 686)**，该版本不含 `a646578` 的 `InverseMaskGuard`；当前
仓库 HEAD（`50a34e7`）已包含该修复。结论：这次仍是“未装修复包”的原始
问题，不是修复失效。

### 后置实况第一帧黑（本次有样张）

| 样张 | 模式 | 分辨率 | EV | ISO | Flash | 判断 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| `IMG20261213231453.jpg` | 后置 POP 实况（MotionPhoto） | 3408×5488 | **-7.0** | 50 | 16（未触发） | 封面走官方暗光策略，即“第一帧黑” |
| `IMG20261213231502.jpg` | 前置 POP 实况（MotionPhoto） | 5456×8784 | **-5.33** | 200 | 16（未触发） | 同策略，前置同样命中 |

两张都是暗光 + 实况 + 闪光 auto、闪光未真正触发的组合，封面被压低
曝光但拿不到闪光补偿，与 `5631.jpg`（EV -7.0）和 12-12 中午
（EV -5.33）完全同一模式。由此把“实况第一帧黑”定位为：**官方 POP/暗光
夜景策略把实况封面压到极低 EV，闪光未触发时封面近黑；视频走预览链，
不受影响**。修复方向维持文档前面的判断：按 Muse `XpanLiveFeature.liveev`
的思路给 POP 实况封面做曝光校正，或在 POP 实况路径拦掉该夜景策略；
实施前先在同样条件下模块开/关各拍一张，确认 EV 压低确实来自官方策略。

### 3.6.16 首轮 EV 修复未生效的原因（2026-12-14）

最新后置暗样张为 `IMG20261214195200.jpg`，媒体数据库元数据是
`3408×5488`、ISO 50、快门 `1/73s`、MotionPhoto 实况；成片 EXIF 仍是
`-7.0EV`。3.6.16 的实时日志里，`CameraImplementation` 只出现了
`POP live cover EV probe original=0 (0.0 EV), live=true`，没有出现
`exposure raised`，说明当时只挂的 `sink` / `ev` 两个入口没有碰到最终
写入负 EV 的请求。

Muse 的 XPAN 修复也遇到过同一问题：只挂一个 setter 时，修正值完全不落地。
3.6.17 因此改为枚举 `CameraImplementation` 中所有参数包含
`CaptureRequest.Key` 和 `Object` 的 setter，逐个安装同一个窄范围修正；
同时在真正出现 `-4EV` 以下请求时记录一次调用栈。修复仍只在
`retroCamera + 实况开启` 时工作，不改普通 POP 静帧和正常预览。

### 3.6.18 仍未修正成片 EXIF 的原因（2026-12-14）

3.6.18 新增了 `CaptureRequest.Builder.set` 兜底，并在日志中确认它确实
命中最终请求：

```text
POP live cover EV probe original=-2090 (-6.33 EV), live=true, setter=set
POP live cover exposure raised original=-2090 (-6.33 EV), effective=-330 (-1.0 EV)
```

调用栈来自：

```text
Camera2Impl.takePicture
  -> CaptureRequestBuilderProxy.setParameter
  -> CaptureRequest.Builder.set
```

但实测成片 EXIF 仍是 `-6.3EV`。原因是 `Camera2Impl.takePicture` 在
构造请求前先读取 `CameraRequestTag.mCaptureEvList`。Builder 兜底只改了
最终 HAL 请求，原数组仍保存 `-2090`，APS 和后续 EXIF 元数据继续从原数组
取值，因此请求端修正和成片元数据发生了分叉。

### 3.6.19 修复

- 在 `Camera2Impl.takePicture` 入口按参数类型挂载 `CameraRequestTag`
  归一化器。
- 仅当 `retroCamera + 实况开启` 时处理；只替换 `mCaptureEvList` 中小于或
  等于 `-4EV` 的项，默认下限仍为 `-1EV`。
- 同步记录修正前后的完整 EV 数组，确保请求、APS 和 EXIF 使用同一组值。
- 保留 `CaptureRequest.Builder.set` 兜底，覆盖绕过该标签数组的其他请求路径。
- APS 探针现在会从 `ApsCaptureResult.getTotalResult()` 读取真实
  `CONTROL_AE_EXPOSURE_COMPENSATION`，并输出 `captureEvList`，便于下次直接
  判断成片元数据是否已同步。

## 根因（反编译 .tmp_camera_base.apk 确认）

1. `GLES20Canvas.<init>`（`com.oplus.camera.common.gl.n`）只在
   `ka.l0.m0()` 返回 true 时创建反色遮罩着色器，赋给字段 `k0`
   （顶点 `R.raw.texture_vertex_shader_inverse_mask` + 片元
   `R.raw.draw_inverse_mask_shader`，类 `com.oplus.camera.common.gl.y0`）。
2. `ka.l0.m0()` 读取 feature key `com.oplus.feature.colorful.screen.torch.config`
   （`CameraConfig.v(key, "0")`，按二进制解析后测试 bit 4），并且结果缓存在静态
   变量 `ka.l0.p` 里。这台设备（PKJ110）上它为 false，因此整个进程内
   每个画布的 `k0` 都是 `null`。
3. 预览 UI 的绘制方法 `fq.b1.dh`（`CameraPreviewUI`）在闪光灯补光（屏幕补光）
   路径中仍然会调用 `GLES20Canvas.r0(RectF, float, float[], float)` —— 这是
   屏幕补光的反色圆角矩形遮罩，颜色由
   `InverseManager.getInverseColor(Context)` 提供 —— 而 `r0` 第一行就是
   `iget-object k0` + `invoke-virtual k0.s()`，没有判空。
4. 于是：暗光 + 前置 + 闪光灯补光 → 补光遮罩开始绘制 → GL 线程 NPE →
   相机闪退。两次崩溃、两个进程，全部命中。

为什么白天不复现：补光遮罩只在闪光灯补光真正启动时才绘制（`fq.b1.dh` 里还有
基于 `SystemClock.uptimeMillis()` 的渐亮动画条件），光线充足时用户开的补光
不会进入这条绘制路径，所以同一步骤看起来“没事”。

排除项：

- 模块的 `FillLight`（AI 人脸补光）只是静态人脸检测 + 成片处理 +
  TextView 提示胶囊，既没有 hook `CameraConfig` 的
  `colorful.screen.torch.config`，也不触碰 GL；崩溃发生时
  `persist.omnicam.fillcloud` / `persist.omnicam.fillstill` 都是关闭状态。
- `LogLutDirect` / `MasterPhysicalVignette` 都没有改过 `k0`、
  `ka.l0.m0()` 或任何 `gl.y0` 字段；崩溃字段为空是官方代码自己的构建门
  造成的，只是 POP 前置 + 补光这个组合会把官方这条未判空的路径踩出来。

## 修复（app/src/main/java/local/jiege/hook/gl/InverseMaskGuard.java）

- 在 `com.oplus.camera.common.gl.n` 的每个构造函数返回后检查 `k0`
  （按名字优先，找不到名字时退化为“唯一的空着色器字段”这一结构性判断）；
  若为 `null`，就在正在构建画布的 GL 线程上，用同版本 APK 的两个 raw 资源
  反射重建出官方本来要创建的那个着色器，赋回去。
- 效果上等价于官方在 `m0()=true` 设备上的行为：`fq.b1.dh` 的补光遮罩绘制
  恢复正常，不再 NPE。着色器只在画布创建时重建一次，每帧零开销。
- `ModuleEntry` 在 `ViewfinderHdr` 之后注册（`InverseMask: inverse mask guard`），
  编译通过（`gradlew compileDebugJavaWithJavac`）。

## 验证清单（下次真机测试）

1. 暗光环境下：POP 前置 → 打开闪光灯补光 → 连拍多张，确认不再闪退；
   日志应出现 `InverseMask: rebuilt missing inverse-mask shader k0 ...`。
2. 普通照片模式前置 + 闪光灯补光同样过一遍（同一绘制路径，应同样受益）。
3. 光线充足时 POP 前置自拍回归一遍，确认补光遮罩关闭时无副作用。
4. 遗留：实况拍照第一帧黑屏仍待排查；昨晚日志里还没有直接证据，
   需要黑屏复现时的 verbose 日志（重点看 `live_photo` 首帧回填与
   `video_live_photo` feature 的 `factory asked` 时序）。
