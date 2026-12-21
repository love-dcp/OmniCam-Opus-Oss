# POP 实况封面、补光闪退与大师模式发糊修复（2026-12-21）

状态：本地代码修复完成，当前验证版本为 3.6.35（versionCode 707）。大师/GR
清晰度、POP 前置补光闪退和 POP 后置暗光实况封面均已在 PKJ110 真机验证；
暗光封面的完整定位与两阶段修复过程记录在第四节。

## 一、暗光 POP 实况封面全黑

### 现象与本地证据

- `IMG20261214231308.jpg`、`IMG20261214231357.jpg` 都是 Motion Photo，内嵌视频正常，黑的是静态封面。
- 两张封面的尺寸为约 3408×5488，中央亮度约 4，65%～67% 的像素低于 8。
- APS 元数据仍记录 `resultEv=-1045 / -2090`，即约 -3.17 EV / -6.33 EV。
- 本地日志位于：
  - `work/pop_regressions_20261214/log/verbose_2026-12-12T20_20_29.704657.log`
  - `work/pop_regressions_20261214/log/modules_2026-12-12T20_20_29.705024.log`

调用栈已经定位到最终请求链路：

```text
Camera2Impl.takePicture
  -> CaptureRequestBuilderProxy.setParameter(CaptureRequest.Key, Object)
  -> CaptureRequest.Builder.set
```

### 根因

`PopLiveCoverExposure` 原先只修正：

1. `CameraRequestTag.mCaptureEVList` / `mCaptureEvList`，用于 APS 元数据；
2. `CameraRequest.Builder.set`，用于不可变请求的末端写入。

但在 PKJ110 当前固件中，OPlus 相机自己的
`com.oplus.ocs.camera.metadata.parameter.CaptureRequestBuilderProxy.setParameter`
才是负 EV 写入的正式汇总入口。只挂末端 Builder 时，日志虽然能看到修正，
最终 APS/HAL 结果仍可能保留旧的 `-2090`，封面因此仍按 -6.3 EV 成像。

### 修复

文件：`app/src/main/java/local/jiege/hook/pop/PopLiveCoverExposure.java`

- 在代理层挂载 `setParameter(CaptureRequest.Key, Object)`，复用原有的窄范围
  `correct()` 修正逻辑。
- 保留 `CaptureRequest.Builder.set` 作为兜底。
- 保留 `CameraRequestTag` 的双 EV 数组同步器，保证请求、APS 和成片元数据一致。
- 修正范围不变：只处理 `retroCamera`、实况开启、原始 EV 不高于 -4 EV 的请求，
  默认抬到 -1 EV；普通预览、POP 静帧及正常 EV 请求不受影响。
- 日志改为输出完整的 `entry=类名.方法名`，便于确认实际命中代理还是 Builder。

## 二、前置 POP 实况打开自动闪光灯立即闪退

### 现象与根因

崩溃发生在 GL 线程：

```text
java.lang.NullPointerException
  at com.oplus.camera.common.gl.n.r0(GLES20Canvas.java:120)
  -> this.k0.s()
```

`k0` 是屏幕补光所需的 `draw_inverse_mask_shader`。本机特性门控为 false，
原厂构造器不会创建该 shader，但实况自动闪光路径仍会进入
`GLES20Canvas.r0(RectF, float, float[], float)` 绘制反色圆角遮罩。

原有 `InverseMaskGuard` 只在构造器返回后补建 `k0`。构造器与首次绘制之间存在
竞态，12 月 14 日日志证明补建逻辑已经运行过，但自动闪光切换足够快时仍可能先
进入 `r0`，在对空 `k0` 调用 `s()` 时崩溃。

### 修复

文件：`app/src/main/java/local/jiege/hook/gl/InverseMaskGuard.java`

- 保留构造器返回后的 shader 补建。
- 额外在 `r0(RectF, float, float[], float)` 执行前再次检查并补建 `k0`。
- `repair()` 改为返回是否已确保 shader 非空。
- 若本机资源或字段形态变化导致补建失败，仅跳过这一次装饰遮罩绘制，
  避免 GL 线程空指针；不全局关闭屏幕补光，也不修改原厂门控。
- 失败日志只记录一次，避免每帧刷日志造成卡顿。

## 三、大师/哈苏与 GR 预览、成片发糊

### 现象与本地证据

清晰样张 `IMG20261220211558.jpg`、`IMG20261220210444.jpg` 的白纸区域拉普拉斯
方差分别为 721.6、584.9；模糊样张只有约 59～208。

MakerNote 对比：

| 样张状态 | `blacksoft_type` |
| --- | ---: |
| 模糊 | 2 |
| 清晰 | -1 |

`work/master_sharpness_20261220/modules.log` 第 2074、2471、5655 行显示，
高像素和 GR 在用户没有选择柔光时已经自动执行：

```text
StockSoftLight: soft light opened for gr's capture request, index=1
StockSoftLight: soft light opened for highPixel's capture request, index=1
```

因此发糊不是对焦或锐化不足，而是请求层误开了原厂柔光处理。

### 根因

- `SoftLight.typesForMode` 被模块扩展后，高像素借用 `common` 的柔光列表，
  GR 借用 `professional` 的柔光列表。
- 原厂 `bg.c.f()` 在真实模式名 `highPixel` / `gr` 下取不到用户的柔光选择时，
  会回落到索引 0；重排后的列表把该值映射到非 none 项。
- 原厂 `j4()` 又依赖被模块扩展过的“支持柔光”判断，于是
  `StockSoftLight.installCapture()` 只要发现索引不是 none，就无条件写入
  `SOFT_LIGHT_OPEN=true`，把借用列表的默认值误当成当前模式已选择柔光。

### 修复

文件：`app/src/main/java/local/jiege/hook/softlight/StockSoftLight.java`

- 使用 `WeakHashMap` 按 `FilterPresenter` 实例记录当前模式下的明确用户选择，
  不依赖共享 MMKV 值，也不把状态带进其他模式。
- hook 界面实际回调 `eg.m.q(int, boolean)`：该回调由柔光条交互进入，
  其 `e` 字段就是对应的 `FilterPresenter`。
- 高像素、GR 只有在当前 presenter 确实收到过当前模式的非 none 选择时，
  才在采集请求写入 `SOFT_LIGHT_OPEN=true`。
- 没有用户选择时不再开柔光；用户主动选择柔美、朦胧、梦幻仍保持原功能；
  重新选择“无”会记录 `selected=false` 并停止打开。
- 使用弱键后 presenter 回收时记录自然清理，不增加长期对象驻留。

## 四、验证结果

- 三处修改均通过 `git diff --check`。
- `.\gradlew.bat :app:compileDebugJavaWithJavac --console=plain` 编译通过。
- 已构建并安装 3.6.32（704），KernelSU 热更新报告模块无需重启即可生效。
- 真机日志确认以下新入口均已安装：
  - `InverseMask: guard installed ... r0(RectF,float,float[],float)`；
  - `PopPort: POP live cover CaptureRequestBuilderProxy hook installed`；
  - `PopPort: POP live cover exposure guard installed, floor=-330 units`；
  - `StockSoftLight: soft light user choice tracker installed`。
- 大师模式样张 `work/verify_3632_20261221/master.jpg` 的白纸区域拉普拉斯方差为
  602.2，GR 样张 `work/verify_3632_20261221/gr.jpg` 为 585.7，均回到历史清晰
  样本的 584.9～721.6 区间；日志不再出现无用户选择时自动执行
  `soft light opened ... index=1`。
- 用户反馈清掉相机数据后不再出现模糊感。结合样张和日志，历史相机数据中残留的
  柔光状态确实可能让旧问题表现为“清理数据后消失”；当前版本仍需防止模式借用
  列表把默认索引误写为柔光开启，不能把清理数据当作修复手段。
- 截至设备日志 2026-12-21 08:01，后置 POP 实况和自动闪光已打开，但请求原始 EV
  为 `0.0 EV`。整套日志中没有 `POP live cover exposure raised`、负 EV 触发记录、
  `repair failed`、`FATAL EXCEPTION` 或 `PreviewGLThread` 崩溃记录，因此只能确认
  当前亮环境下没有回归，不能把两项暗光修复标记为实测通过。

### 3.6.33 至 3.6.35：暗光 POP 实况封面的最终定位

同一暗光环境下，照片模式实拍为 `EV 0`，确认环境测光与传感器工作正常，欠曝只发生
在 POP 实况且暗光时原厂生成的静态封面括号。

3.6.33（versionCode 705）已经证明以下修改仍不充分：

- `CameraRequestTag.mCaptureEVList` 与 `mCaptureEvList` 均已从
  `[0, -1045, -2090, ...]` 改为 `[0, -330, -330, ...]`；
- 标准 `CONTROL_AE_EXPOSURE_COMPENSATION` 请求已是 `0 / -1 EV`；
- 即使清空 `CameraRequestTag.mCaptureEtList`，APS/HAL 逐帧结果仍返回
  `resultEv=-1045`、`-2090`，最终封面仍按 `-2090 = -6.33 EV` 成像。

反编译当前相机 APK（SHA-256
`e8be6d3fb97afb85f03586135ae042786ede0851492a24a9d0b60ae8af6b002f`）后确认：

1. `APSClient.fillDecisionResult` 把 `previewdecision_evlist` 写入
   `ApsAdapterDecision.DecisionResult.mCaptureEVList`；
2. 同步 `previewDecision` 和异步 `fillDecisionResult` 两条路径都会把该决策交给模式层；
3. `BaseMode` 再把它复制到 `CameraRequestTag`，最后由 `Camera2Impl` 同时设置标准
   AE 补偿键和私有键 `com.oplus.MFSRCaptureEVList`；
4. 到 `takePicture` 才修改标签，已经晚于 APS 决策和原生服务保存原括号的时机。

3.6.34（versionCode 706）因此新增决策出口修正：

- 在 `APSClient.fillDecisionResult` 返回后、`previewDecision` 返回后以及
  `DecisionResult.copyFrom` 之后检查 `mCaptureEVList`；
- 仅在 POP、实况开启且存在不高于 -4 EV 的深负值时，把所有负值抬到配置下限；
- 同时清空配套的 `mCaptureETList`；
- 对 `com.oplus.MFSRCaptureEVList` 私有请求数组执行同样修正并记录原值；
- 增加 `ApsCaptureResult` 逐帧探针，记录 `mIndex`、曝光时间、ISO、结果 EV 与请求
  MFSR 数组，确认最终封面落在哪一帧。

真机日志
`work/pop_livecover_20261221/modules_3634_verify.log` 确认决策修正生效：

```text
APSClient.fillDecisionResult
before=[0, -1045, -2090, 0, ...]
after =[0, -330, -330, 0, ...]
MFSR EV request value=[0, -330, -330, 0, ...]
```

此后 8 帧 `ApsCaptureResult` 只出现 `resultEv=0` 和 `resultEv=-330`，不再出现
`-1045` 或 `-2090`。`IMG20261221082648.jpg` 的 EXIF 为 `EV 0`、`1/100 s`、
`ISO 100`，用户目视确认这次封面正常。

3.6.35（versionCode 707）修正了决策对象字段名大小写：`DecisionResult` 使用
`mCaptureETList`，而 `CameraRequestTag` 使用 `mCaptureEtList`；之前的统一清理函数
只处理了后者，日志显示决策对象仍保留 20 个零值。修正后真机日志
`work/pop_livecover_20261221/modules_3635_verify.log` 显示：

- 决策括号仍从 `[0, -1045, -2090, ...]` 修正为 `[0, -330, -330, ...]`；
- `mCaptureETList` 已从 20 个零值清为 `null`；
- APS 元数据中的 `captureEtList=null`，请求双数组均为 `[0, -330, -330, ...]`；
- 8 帧结果只出现 `0 / -330 EV`。

3.6.35 新拍的 `IMG20261221083010.jpg`、`IMG20261221083012.jpg` 均为
4432×4464，EXIF 均为 `ExposureBias=0`、`1/14 s`、`ISO 12800`。至此可以确认
暗光封面的根因和修复不是数字提亮，而是把原厂为自动闪光准备的深负曝光括号在 APS
决策阶段准确截断，并保持请求、私有 MFSR 键、逐帧结果与最终 EXIF 一致；用户已在
真机目视确认 3.6.35 封面正常。

## 五、下次真机验证清单

注意：该手机为临时 Root，只重启相机进程或使用 KernelSU 热更新，禁止硬重启和
手机关机。

### 1. 暗光 POP 实况封面

触发条件：仅在暗光下，原厂 POP 才会把静态封面请求压低到约 -5.3～-7 EV；亮环境
通常保持 0.0 EV，不会进入修复分支。

1. 暗光、POP、后置、实况开启、闪光灯自动，拍 2～3 张。
2. 日志应出现：
   - `POP live cover CaptureRequestBuilderProxy hook installed`
   - `entry=com.oplus.ocs.camera.metadata.parameter.CaptureRequestBuilderProxy.setParameter`
   - `exposure raised ... effective=-330 ...`
3. 相册封面不应近黑，APS/EXIF 不应再记录 `-2090` / -6.3 EV。
4. 再测实况关闭或正常亮光环境，确认曝光没有被模块误抬。

### 2. 前置 POP 实况与自动闪光

触发条件：仅当前置补光在暗光下真正启用时，原厂路径才会绘制反色遮罩并访问
缺失的 `k0` shader；亮环境不会触发该路径。

1. 先切前置 POP，再打开实况，最后把闪光灯切到自动并立即连拍。
2. 日志应出现 `InverseMask: guard installed`，其中 `inverseDraw` 指向
   `com.oplus.camera.common.gl.n.r0`。
3. 不应再出现 `PreviewGLThread` 空指针；多切几次屏幕补光开/关继续确认。
4. 如果日志出现 `repair failed`，当前版本会跳过该次遮罩绘制，预期仍不闪退，
   但需要把日志带回继续修正 shader 重建。

### 3. 大师/哈苏与 GR 清晰度

1. 进入大师/哈苏，不碰柔光，直接拍白纸；日志应出现
   `soft light not opened ... no explicit user selection`，而不是
   `soft light opened ... index=1`。
2. 成片应恢复清晰，MakerNote 的 `blacksoft_type` 应为 -1。
3. 主动选择柔美、朦胧、梦幻，日志应出现 `soft light user choice ... selected=true`
   和 `soft light opened`，确认功能未丢失。
4. 选择“无”后日志应为 `selected=false`，后续请求不再打开柔光。
5. GR 与大师互切后重复步骤 1，确认 borrowed 列表不会再次串入柔光状态。
