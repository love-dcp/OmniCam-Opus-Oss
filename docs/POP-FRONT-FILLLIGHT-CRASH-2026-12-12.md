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
