# POP 前置闪光灯补光闪退排查与修复（2026-12-12）

## 反馈现象

- 网友反馈：POP 模式前置自拍，打开闪光灯（屏幕）补光会闪退。
- 用户昨晚（2026-12-11 深夜）复现过两次；今天上午光线充足时重试没有复现。
- 另一个反馈：实况拍照第一帧黑屏。昨晚出现过，今天未复现，尚未定位（见文末遗留）。

## 5631.jpg 的定位结论

`5631.jpg` 即 `/sdcard/DCIM/Camera/IMG20261211225631.jpg`，已拉取到本地
`logs/photos/IMG20261211225631.jpg`（仅读取了元数据，未打开原图）。

| 项目 | 值 |
| --- | --- |
| 拍摄时间 | 2026-12-11 22:56:31 |
| 模式 | `retroCamera`（POP），后置主摄（f/1.8，ISO 80，等效约 23mm） |
| 尺寸 | 3408×5488（约 18.7MP） |
| 进程 | PID 30836 —— 与 23:03 的两次崩溃属于同一个相机进程 |
| 配套实况视频 | 相机目录内没有同名视频文件，是单张成片 |

日志里 22:56:31.750 有 `PopPort: rear POP algorithms [...]`，`ShutterCount: capture
request in mode retroCamera`，说明这张是崩溃前约 7 分钟的后置 POP 正常成片，
可作为前后对比的参考样张。它本身与闪退没有因果关系。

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
