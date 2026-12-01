# AI 人像补光（AI fill light）

拍前检测人脸、拍后本地提亮面部阴影。本地实现，不依赖相册那套云端补光（aiunit → plugin-cloud_fill_light → 上传/轮询/下载）。

## 组成

| 文件 | 作用 |
|---|---|
| `hook/filllight/FillLight.java` | 入口：挂在 `com.oplus.camera.jni.FormatConverter.getDataFromHardwareBuffer`，拿到 JPEG 后按门限决定是否补光 |
| `hook/filllight/FillLightFaces.java` | 决策层：读 `FaceView` 当前人脸数组，显示预览左上角「人脸补光」胶囊 |
| `hook/filllight/FillLightEngine.java` | 补光：YCbCr 皮肤色定位人脸 → 实测脸部/场景亮度 → 径向柔光提亮（阴影优先、增益上限 2.0、脸够亮则不动图） |
| `ModuleSettings` | `ai_fill_light`（默认开）、`ai_fill_light_strength`（0-100，默认 60） |
| `InteractionScreen.kt` | 设置项「AI 人像补光」 |

拍照链路门限：JPEG ≥900 KB 且是 JPEG 魔数 → 设置开 → 6 秒内见过人脸 → `render()`。

## 人脸探测（已修，真机验证通过）

早先挂在 `FaceView.h(Face)`，该方法在整个 APK 里**没有调用者**，所以 hook 装上了但永不触发、胶囊不显示。
现改为 hook `FaceView.onDraw(Canvas)` 的 after，读字段 `l`（`[Landroid/hardware/camera2/params/Face;`，全 APK 唯一写非空人脸数组的地方）。

混淆名依赖只有 `FaceView.l`；相机 APK 升级后若失效，按 `work/HANDOVER-20261201-filllight.md` 4.2 的坐标复查。

真机（PKJ110 / 原厂 7.006.352 / 模块 3.1.60-586）：
- 日志 `face probe installed on ...FaceView.onDraw`、`face probe live: first onDraw`、`face pill added to PreviewFrameLayout`
- 前置取景有人脸时出现「人脸补光」胶囊，人脸框正常绘制。

胶囊的显示与交互（2026-12-01 16:36 定稿）：

- **位置**：顶部栏水平居中（56 dp）。左侧闪光灯/实况照片按钮组到 ~246 px 结束、菜单从 ~942 px 开始，中间是唯一不压控件的空位；早先放在左边 16 dp 会盖住闪光灯按钮。
- **触摸**：`clickable = true` + 空监听，**吃掉触摸**。它只是状态提示不是按钮；早先不可点击时触摸会穿透到预览，点中亮处就触发点测光、AE 压曝光，成片变暗（用户实测踩到）。
- **刷新**：`onDraw` 只负责拿到 FaceView 实例，之后每 500 ms 轮询读一次 `FaceView.l`。人像模式下这个覆盖层不是每帧重绘，只靠 `onDraw` 会出现「4 秒后自己淡出、过一会儿又出现」的闪烁。
- **状态缓存**：`pillShown` 避免轮询每 500 ms 都去动视图；新建胶囊时先清掉缓存，否则第一次淡入会被吞掉。

## 成片链路：当前覆盖不稳定（未完成）

`FormatConverter.getDataFromHardwareBuffer` 是调色板（`MasterStill`）同款 JPEG 出口，但实测**不是每条成片都经过它**：

| 场景 | hook 是否收到帧 | 落盘尺寸 |
|---|---|---|
| 照片模式（前置自拍）16:03 | 否（无任何日志） | 4928×6560（32 MP） |
| 人像模式（前置）16:04 | 是，两次 `still 3076x4096` | 4928×6560（32 MP） |
| 后置 16:06 | 否 | 4928×6560（32 MP） |

- 收到帧时引擎工作正常：15:59 那次 `face=0.49 scene=0.58` → `fill applied lift=0.05 in 1559 ms`。
- 但落盘文件是 32 MP，而 hook 拿到的是 3076×4096（12.6 MP）。两者尺寸不一致，说明该出口拿到的是中间/预览副本，**成片是否被补光无法用尺寸对上**。

### 落盘证明（2026-12-01 16:11 两张对照）

用户拍了「关补光 / 开补光」两张，日志确认第二张确实执行了 `fill applied lift=0.05`（16:11:34，保存前 0.4 s）。
把两张的 JPEG 段结构逐段比：

| 文件 | 段结构 |
|---|---|
| `IMG20261201161117.jpg`（未补光） | APP1 14308 / APP1 955 / APP2 88 / APP2 564 / APP4 65535 / APP4 3819 / DQT / SOF / DHT / SOS |
| `IMG20261201161132.jpg`（补光） | APP1 16459 / APP1 955 / APP2 88 / APP2 564 / APP4 65535 / APP4 3152 / DQT / SOF / DHT / SOS |

`Bitmap.compress` 重编码只会写 APP0 + 我们拼回去的 APP1，**不会**带 APP2/APP4 厂商块。两张结构一致 → 落盘的不是我们改过的那份字节。
再加上 12.6 MP ≠ 32 MP，结论确定：**这条出口改的是中间副本，成片没被补光**。

因此成片补光默认关闭（`persist.omnicam.fillstill`，默认 0）；`setprop persist.omnicam.fillstill 1` 可重新打开做实验。设置页文案同步改为「预览提示」，不再宣称成片提亮。

## 走 GL/YUV 阶段：现状与目标

补光本质是「按人脸位置做径向增益」，放在渲染/编码之前做，预览所见即所得、成片天然带上，且不经过二次压缩。

**先厘清一件事**：本模块已有的 `hook_yuv_prep` / `hook_yuv_bind` / `hook_yuv_uniform`（见 `docs/MODULE.md` 的 POP 鱼眼一节）是 `libmsnativefilter.so` 里的 GL 着色器钩子，**只在 POP 走美摄滤镜时生效**，普通照片/人像成片不经过它，不能直接复用。

相机进程里真正碰到全分辨率像素的库（`/proc/<pid>/maps` 实测）：

| 库 | 角色 | 可否下手 |
|---|---|---|
| `libapsyuv.so` / `libapsjpeg.so` / `libapsultrahdr.so` | APS 原生 YUV / JPEG / Ultra HDR | 全分辨率所在，闭源；有导出符号才谈得上 inline hook |
| `libBokehPre.so` | 人像虚化前处理 | 人像模式全分辨率，闭源 |
| `libBasicTonePhoto.so` | **本模块自己的路由库**（`tools/basictone_router/router.c`） | 只在 POP / 大师 / 调色盘 / Ultra HDR 链路被调用，且 `process()` 的输入输出是不透明句柄，加 GL pass 需要自己拿 EGL 上下文 |
| `libmsnativefilter.so` | 美摄滤镜（POP、相册编辑器） | 已有补丁与着色器注入经验，但覆盖不到普通拍照 |

**结论**：GL/YUV 方案在这个代码库里等于「给闭源原生库打像素级补丁」，不是加一个 Java hook。三条候选路线按性价比排序：

1. **人像模式优先**：`libBokehPre.so` 在虚化前处理全分辨率 YUV，正好是「人像补光」的目标场景。先枚举它的导出符号，找拿到 YUV 平面指针的入口，在 CPU 上按行做径向增益（人像常用 12 MP，内存与耗时可控）。
2. **通用照片**：查 `libapsyuv.so` 是否有可 hook 的 YUV 处理入口；没有就只能走 APS 的算法节点（`libAlgoInterface` 加节点这条路模块已经在用，但加的是流水线节点、不是像素处理）。
3. **只做 POP/滤镜场景**：复用 `libmsnativefilter` 的着色器注入，覆盖窄但落地快。

共同前置工作：把人脸矩形（`FaceView.l` 的 `Rect`）映射到成片坐标系，并把「是否需要补光」的测量从「拍后测成片」改成「预览帧测」，否则增益没法逐帧决定。

### 硬约束：不能影响其它模式的成片

用户明确要求：改 GL/YUV 时其它模式的成片必须一模一样。落地时按这四条守：

1. **模式白名单**：只对人像模式（必要时再加单独验证过的模式）生效。判定用当前模式的标识，不靠「有没有人脸」这种间接条件——后置照片、专业视频、哈苏超清、理光 GR、POP 都不进这条分支。
2. **恒等直通**：未命中时增益必须是 1.0，走原字节/原纹理，不做「算完再乘 1」。任何异常、缺参数、人脸坐标对不上，一律直通并只记一条日志。
3. **单一总开关**：设置里的「AI 人像补光」关掉时，原生侧连参数都不读，保持原路径零改动。
4. **回归口径**：验收时对同一场景在「开/关」两种状态下逐模式拍对照，比较成片的亮度直方图与关键区域像素；非人像模式要求完全一致（不看「看起来差不多」）。

优先级建议：先做人像（`libBokehPre.so`），因为那正是补光的目标场景，且只影响一个模式，最容易守住这条约束。

### 恒等钩子实测（2026-12-01 16:44，模块 3.1.60-586）

`app/src/main/cpp/fill_light_probe.cpp` 对 `libBokehPre.so` 的五个 C++ 入口挂了恒等钩子（不改像素、原样转发返回值），真机人像拍照结果：

| 入口 | 是否命中 |
|---|---|
| `GLBokehPre::processMaskBuffer` | **命中**（3 次） |
| `GLBokehPre::processYUVBuffer` | 未命中 |
| `GLBokehPre::processTextureByMask` / `_Liuse` | 未命中 |
| `GLBokehPre::processTextureCopy` | 未命中 |

拍摄前后对比 `/proc/<pid>/maps`，只多加载了 `libFDClite.so`（人脸检测），没有新的虚化库。

结论：**这个库在成片链路里只处理蒙版，图像本体不经过它**。补光要改的是图像平面，这条路走不通。

再看下一个候选：`libapsyuv.so` 的导出符号全是 libyuv（`ConvertToI420`、`NV21ToYUV24`、`ConvertFromI420` 等），是所有模式共用的颜色转换，挂上去必然影响其它模式的成片，违反上面的硬约束。

所以「GL/YUV 阶段」在本机型上**没有干净的落点**，需要换思路：

1. **预览层补光**：改预览 GL，所见即所得，但成片仍不生效（只能当取景辅助）。
2. **拍后云端补光**：复用相册同款 aiunit `fill_light` 插件，只对「人像 + 逆光」的照片异步回写。质量最好，不影响任何模式的拍摄链路；代价是联网、上传与延迟。
3. **拍后本地改写文件**：32 MP 需 128 MB 位图，且会破坏厂商 APP 段与实况照片 MPF，不推荐。

恒等钩子保留在代码里（`nativeOff("filllight")` 可关），用于将来验证新落点。

## 已知代价

- 强度只有默认值 60，设置页暂无滑杆。
- 曾经的成片路径在相机线程同步跑，12.6 MP 约 1.5 s；现在默认关闭，不再产生这笔开销。
