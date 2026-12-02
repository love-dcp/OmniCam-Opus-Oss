# AI 人像补光（AI fill light）

拍前检测人脸、拍后给面部补光。有云就用云（系统 AIUnit 的 `cloud_fill_light` 单元），
云不可用或关掉就退回本地提亮。

## 组成

| 文件 | 作用 |
|---|---|
| `hook/filllight/FillLight.java` | 入口：挂在 `FormatConverter.getDataFromHardwareBuffer`，只留本地兜底 |
| `hook/filllight/FillLightFaces.java` | 决策层：读 `FaceView.l` 当前人脸数组，显示预览「人脸补光」胶囊，回答「6 秒内见过人脸吗」 |
| `hook/filllight/FillLightSave.java` | **触发器**：挂在 `in.k.a(CameraPicture)`，按模式白名单 + 帧类型 + 人脸，确定这次快门对应哪个文件 |
| `hook/filllight/FillLightCloud.java` | 云端通道：AIUnit 上传 → 等插件回传补光图；单线程串行，`settled()` 等尺寸稳定 |
| `hook/filllight/FillLightBake.java` | 回写：把答案当光照测量，乘回原图，保住元数据与主图后面的帧；快门后约 9 秒出片，随后后台守 4 分钟，相机覆盖大稿后自动重补 |
| `hook/filllight/FillLightEngine.java` | 本地补光：YCbCr 皮肤色定位 → 径向柔光提亮（增益上限 2.0） |
| `ModuleSettings` | `ai_fill_light`（默认开）、`ai_fill_light_strength`（0-100，默认 60）、`ai_fill_light_scene`（默认关） |
| `InteractionScreen.kt` | 设置项「AI 人像补光」「AI 环境补光」 |

总开关：**任意一个**设置项开 **且** `persist.omnicam.fillcloud != 0`（关掉 prop = 不走云端，只留本地兜底）。
`persist.omnicam.filldebug=1` 会把上传帧/答案/原图留到 `/sdcard/DCIM/omnicam_fill/`。

### 人像补光与环境补光是两个开关

`ai_fill_light`（默认开）只管"画面里有过脸"的照片；`ai_fill_light_scene`（默认关）让**没有人脸**的
照片也走同一条云端链。闸门在 `FillLightSave.consider()`：

```java
if (!FillLightFaces.faceRecently() && !Settings.get(AI_FILL_LIGHT_SCENE)) return;
```

两个开关互相独立：只开环境补光、关掉人像补光，风景照和有人脸的照片都会补；反过来只补有人脸的。
环境补光默认关，因为每张照片都要上传（约 430 KB）并等 5~9 秒，而相机的自动测光已经把正常曝光的
场景处理好了；`MIN_PEAK = 1.03` 会在云端认为"没什么可改"时直接跳过重编码。

#### 云端不接受没有人的画面（实测，3.1.66）

打开环境补光拍一张照片模式的无脸场景（`IMG20261202142151.jpg`，红牛罐 + 桌面），插件回的是：

```
AIUnit-Plugin-FillLightEngine: FILLLIGHT decryptData:
  {"code":3000607,"message":"无人物主体","reqId":"17961925167660a81685302039426678"}
FillLightCloud: no imgUrl in the answer
FillLightCloud: fill for IMG…142151.jpg took 22726 ms, no answer
```

**`cloud_fill_light` 只做人物补光**，没有人物主体就回 `3000607`、不下发图片。所以原来那道
人脸门控不是产品上的保守选择，是服务端的硬限制 —— 环境补光接云端没有意义，只会白传 647 KB、
白等 22 秒（`WAIT_MS = 20_000` 加上首帧往返；插件把错误吞了，`process()` 回的是 `kErrorNone`，
相机侧读不到这个 code，只能靠超时兜底）。

要真正的环境补光，只能走本地：`FillLightBake` 已经在 32 MP 全图上做解码/逐像素/重编码
（实测 1340 ms），把"增益"从云端答案换成自己算的阴影提升曲线即可，不需要网络。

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

---

## 云端补光（2026-12-01 17:45 更新）

> **完整交接见 [`docs/FILLLIGHT-HANDOVER.md`](FILLLIGHT-HANDOVER.md)。** 这里只留结论。

### 已打通

从相机进程成功调起系统 AI 单元 `cloud_fill_light`（单元 185618458 / 版本 1014，插件
`plugin-cloud_fill_light-...-full-domestic-33-aall-release.apk`）：

```
AIUnit-60-SubScheduleCoord: onProcessAdmit: allow cloud_fill_light
AIUnit-60-PluginCloudUnit(cloud_fill_light): preCheck ... kErrorNone
AIUnit-Plugin-FillLightEngine: FILLLIGHT FillLightEngine processInner
AIUnit-60-PluginCloudUnit(cloud_fill_light): process end ... code: ProcessResult(errCode=0)
```

这推翻了「相机 APK 没有 aiunit/filllight 包所以走不通」的早期判断——通用单元 + bridge 反射是可行的。

### 仍卡住：插件读到的 `methodType` 是空串

插件读的 key 是**双前缀** `custom::custom::filllight_method`，读不到就 `sendErrorCallbackMessage` 后直接返回，
`cost 0~3 ms`、不上传、无 `imgUrl`。

参数传递链本身完整（`AiClient.applyFramePackage` → `FramePackage.mergeParam(inputSlot.d)` → `ParamPackage.mergeParam`，全程不二次加前缀），
`FrameInputSlot.i(String,String)` 会加一次 `custom::`，所以写入端应产出一个双前缀 key。
待验证的是「反射究竟有没有走到 `base.k.i`」，以及 `timeoutValue` / `needGainmap` / `asyncPollInterval`
这三个插件用 `getParamInt` 读的参数**必须传 Integer 而不是 String**。

### 落盘核验：用户反馈的「有点效果」不是本模块

`IMG20261201172436 / 172448 / 172635` 与对照 `164429` 全部为 4928×6560，
APP2 厂商段（88 + 564）**四张都完好**。`Bitmap.compress` 重编码绝不会写 OPPO 的 APP2，
所以四张都没有本模块的字节。日志同向印证：三次均为 `FillLightCloud: no imgUrl in the answer`。

### 输出形态

结果写在插件自己 `new` 的 `FramePackage` 共享内存里：`imgUrl`（JPEG 字节，不是 Bitmap）、
`gainmapUrl`（`needGainmap=1` 时才有）。当前代码读 `output.framePackage.removeShareMemory("imgUrl")`
位置是对的，日志 `removeShareMemory: not found for imgUrl` 说明只是没人往里放。

---

## 云端补光：全链路打通（2026-12-01 20:10）

`FillLightCloud` 现在能从相机进程拿到**云端补光后的整张图**，真机跑通：
`fill took 6792 ms, 543421 bytes`。

### 三个真凶，全部由相册自己的调用方反汇编确认

参照物是相册编辑器里的 `com.oplus.aiunit.filllight.client.FillLightClient.handleFillLightInput`
（`work/gallery3d/dump8.txt` 偏移 `0ac5e0`）——线上唯一被证明可用的调用：

```
input.setCustomParam("custom::filllight_method", "method_fill_light")
input.setCustomParam("pkg", pkg)
input.setCustomParam("uid", uid)        // 相册给的是随机 UUID，不是账号
input.setCustomParam("requestId", ...)
input.setParamInt("timeoutValue", timeout)
input.setParamInt("needGainmap", needGainMap)
```

| # | 之前写法 | 问题 | 现在 |
|---|---|---|---|
| 1 | `custom("custom::requestId", …)` | `FrameInputSlot.i` 自己会加 `custom::`，于是成了双前缀，插件读不到 requestId/uid/pkg | key 传 `requestId` / `uid` / `pkg`，只有 `filllight_method` 保留 `custom::`（插件按双前缀读） |
| 2 | `setParam("timeoutValue", Integer)` | `base.k.i` 签名是 `(String,String)`，传 Integer 直接 `IllegalArgumentException`（17:51 日志实锤） | 本版 SDK 没有 `setParamInt`，改为直接写 `ParamPackage.setParam`（不加前缀）。插件用 `getParamInt` → `getParamStr` + `parseInt`，存 String 完全可行 |
| 3 | 读完 `process()` 就走 | `process()` 在云端第一条「成功（无图）」就到了，图 3~4 秒后才回传 | 见下：靠 client messenger 收 |

顺带纠正交接文档的两个误判：
- `ParamPackage.getParamInt` 是 `Integer.parseInt(getParamStr(k))`，**不是** `(Integer) map.get(k)`，所以传 String 不会变 0；
- `methodType` 为空时插件并不会走「methodType is null」分支——`getParamStr` 缺 key 返回 `""`（不是 null），
  于是进 `hashCode` 派发、三个分支都不匹配、直接 `return kErrorNone`，这才是 `cost 0~3 ms` 的来源。

### 结果回传必须自带 client messenger

插件把补光图 `addShareMemory("imgUrl", bytes)` 进**自己 new 的** FramePackage，然后
`bridge.sendOnData(...)` → `IAIMessenger.send(frame)`。这个 messenger 是从 frame 的
`package:client_messenger` 参数里取的；`AIContext` 这条路**不会**替我们塞，所以插件打
`sendCallbackMessage messenger == null`，图永远回不来（这才是 `removeShareMemory: not found` 的真因，
不是读太早）。

解法：`tools/aibridge/src/local/jiege/aiunit/ClientMessenger.java`，`extends IAIMessenger.Stub`，
把收到的 frame 里的 `imgUrl` 存进静态字段。占位类 `com/oplus/aiunit/core/FramePackage.java`、
`com/oplus/aiunit/core/callback/IAIMessenger.java` 只为编译，不进 dex。
`ParamPackage.setParam` 对 IBinder 会同时写 `key` 和 `key::class`（值 = `getInterfaceDescriptor()+"$Stub"`），
而 `getParamCallback` 正是用 `key::class` 反射 `asInterface` —— 所以只要 stub 的 DESCRIPTOR 对，
服务端就能把它代理成 `IAIMessenger`。

### 云端真的会挑图：3000603「图像检测结果不通过」

同一套参数，背景里有墙上人像挂画时连续三次被拒；换成干净白墙后立刻 `code:0 成功`。
所以拿不到图时先看上传的那张图（`persist.omnicam.filldebug=1` 会把 `sent_*.jpg` / `answer_*.jpg`
落到 `/sdcard/DCIM/omnicam_fill/`），不要先怀疑参数。

### 仍未解决：补光图到不了成片

`FormatConverter.getDataFromHardwareBuffer` 的返回值被替换后，落盘依旧是 4928×6560 / 17 MB，
而补光结果是 1538×2048（按发送尺寸返回）。和上一轮结论一致：这个出口不是成片。
接入点仍是 `picturestore.CameraPicture.i:[B` / `lin.r.Z`，且因为云端要 5~7 秒，
「拍完再回写」还是「堵住保存等图」是个必须先定的产品取舍。


---

## 补光图落到成片：按文件名精确回写（2026-12-01 21:00 重写）

上一节「仍未解决」已被推翻：**不去碰 `FormatConverter` 的返回值，改成拍完再回写成片**。
`FillLightBake` 在云端答案回来之后，把答案当**光照测量**用：

1. 上传帧与答案各降到 64 格长边，逐格算 luma 比值 = 增益场（3×3 均值平滑，夹在 [1.0, 2.2]）；
2. 增益场双线性插值乘到 32 MP 原图（只乘不减，增益 ≤1.0001 的像素直接跳过）；
3. 重编码，然后把原文件的**全部头部段原样拼回去**、把主图后面挂着的帧按平移后的偏移接回去，
   覆盖写、`MediaScanner` 刷新。

### 落点：`in.k.a(CameraPicture)`，不再靠 mtime 猜

旧实现是「云端回来后找目录里最新的 `IMG*.jpg`」。这条路有个必踩的坑：相机把 mtime 写成**快门时刻**，
本模块回写时又把它刷成「现在」，所以「最新」在不同时刻指的不是同一张——连拍第二张必被误判成
「已经补过了」（`alreadyRelit` 误拦，见 20:51 那两张样本：人像那张完全没补光）。

现在的落点是照片进入保存队列的那一刻：

```
in.k.a(com.oplus.camera.picturestore.CameraPicture)   // 队列线程，媒体行已存在
```

`CameraPicture` 一次给全所需信息：

| 字段 | 含义 |
|---|---|
| `n` | 帧类型，`jpeg` 才是照片（视频、RAW 走不到这里） |
| `o` | 模式名，白名单用 |
| `g` | 媒体库 Uri，`_data` 就是路径 |
| `mPath` | 队列内部路径，形如 `.pending-<stamp>-IMG20261201215109.jpg` |

`FillLightSave.finalFile()` 把 `.pending-<stamp>-` 前缀剥掉，得到最终文件名，然后以这个文件名
启动补光。一次快门 = 一个确定文件，不再有「猜」的环节。

`CaptureProcessor.handleTakenPicture` 那条路走过，拿到的是 `name=raw`、`jpeg=null` 的 RAW 帧，
不是成品，已放弃。

### 模式白名单

只补 `portrait`（人像）与 `common`（照片），其余全部原样放行。实测模式名：

| 模式 | `o` 字段 | 行为 |
|---|---|---|
| 人像 | `portrait` | 补光 |
| 照片 | `common` | 补光（含实况） |
| 哈苏超清 | `highPixel` | 跳过，`mode highPixel is not filled, leaving the photo alone` |
| 专业 | `professional` | 跳过 |
| 理光 GR | `retroCamera` | 跳过 |

> 注意：`CameraPicture.o` 与相机自己的 `ShutterCount: capture request in mode X` **不是同一个信号**，
> 别拿后者代替前者做判断。

### 主图后面还挂着东西：增益图 + 实况视频

成片不是一张 JPEG，而是「主图 + 增益图 +（照片模式且实况开时）视频」拼在一个文件里。
真机样本（`IMG20261201215316.jpg`，照片模式、实况开）：

```
MPF at 13688, 2 entries
  #0 size=7706225  abs=0        4928x6560 JPEG     ← 主图
  #1 size=964032   abs=7706225  2464x3280 JPEG     ← HDR 增益图
  trailing 9218835 B  → ftyp + moov(2 轨) + free + mdat(8414885) + 第二段 mp4
```

XMP 里的 `Container:Directory` 说明同样一份布局：

```
Item:Semantic="Primary"  Item:Mime="image/jpeg"  Item:Length="0"        ← 长度由"文件总长减去后两项"推出
Item:Semantic="GainMap"  Item:Mime="image/jpeg"  Item:Length="964032"
Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="9218835"
OpCamera:VideoLength="8418101"
```

两点决定回写能不能安全：

1. **主图不写长度**，靠文件总长倒推（17889092 − 964032 − 9218835 = 7706225，正好等于重编码后的主图）。
   所以主图缩小不会破坏目录——后两段长度不变、原样搬过去，等式自然仍成立。
2. **MPF 的偏移是相对 MPF 块自己的 `MM` 字节**，主图变短就整体前移，必须按 delta 平移，
   否则相册会从主图中间去读增益图。

`withTrailing()` 做平移 + 拼接，`shiftMpf()`/`shiftEntries()` 改 MPF，`framesSane()` 在写盘前
逐个核对「每帧真的以 `FFD8` 开头且 size 在界内」。三条检查任一不过就不写。

> 踩过的坑：`Bitmap.compress` 在本进程里输出的是 **MPO**（`mpfAt=1967 sois=2`），直接整段拼进去会让
> 成片出现两个 MPF 块、多出一帧。`splice()` 现在只取编码器首帧、且把它自带的 MPF 段剔掉。

### 人像模式没有实况，照片模式有

实测证据（XMP 结构，不依赖 UI 开关）：

- 人像（`IMG20261201215112.jpg`）：`Primary` + `GainMap`，**没有 MotionPhoto 项**；
- 照片 + 实况（`IMG20261201215316.jpg`）：`Primary` + `GainMap` + `MotionPhoto`(mp4)。

另：哈苏超清没有前置摄像头，别拿前置去测这个模式。

### 相机分两次写同一个文件名，第二次可能晚到十几秒，也可能晚两三分钟

人像模式前置先落一个约 2.3~2.5 MB 的 12 MP 稿到**最终文件名**上，再覆盖成 32 MP
（4928×6560、14 MB）。两段的间隔**不固定**：

- 相机空闲时，32 MP 在十几秒内就落盘，补光直接吃到它——09:15:26 和 10:29:23 两张都是这样
  （`keeping 6 metadata segments` 是 32 MP 的特征，12 MP 稿只有 4 段）；
- 后台还有活（或外部频繁读卡、`force-stop` 打断）时，可以晚到 2~3 分钟，28 秒采样的曲线：

```
2405532  ← 快门后 0.3 s，12 MP 稿
2405532 × 13
2289763  ← 我们补光回写（重编码后略小）
2289763 × 22
（约 2 分钟后）
14533554 ← 相机覆盖成 32 MP
```

这与「放宽 25MP」开关**无关**：关掉 25MP 后仍是同样两段（2.29 MB → 14.53 MB，`4928×6560`）。
所以补光既要能立刻生效（多数情况），也要能在大稿晚到时补回来（少数情况）。

**12 MP 稿是自洽的完整图，不是「账记了钱没到」。** 把相机的小稿抓下来实测：

```
draft_28.jpg  2431150 B  PASS  tail 173466 B, announces 173388
```

3076×4096、自带 173 KB 增益图、`XMP Container:Directory` 里 `GainMap` 的 `Length` 与尾部
正好对齐。它自己声明的一切都在文件里，所以任何「查文件是否写完整」的判据都会放行——包括
`complete()`。而且 12 MP 是合法最终尺寸（关掉高像素时相机就只输出它），与 32 MP 的稿子
只差 4 个像素宽，从内容上分不开。

结论：**不能预判，只能守。** 现在的做法是补完立即登记，由 `omnicam-watch` 每 2 秒
`stat` 一次、守 4 分钟；文件尺寸变了且稳定 1.2 秒，就按新的图再补一遍：

```
FillLightBake: IMG….jpg changed on disk (2289763 -> 14533554 B), the camera finished saving it, filling again
FillLightBake: baked IMG….jpg 14152362 B in 1817 ms, peak gain 1.18
```

**这 4 分钟不是等出片。** 快门 0.3 秒落稿 → 云端 5~9 秒 → 回写 1.7 秒，照片在相册里 **7~11 秒**
就已经是补光版了（3.1.64 的连拍：10:42:59 快门，10:43:08 第一张 baked）。守的是相机稍后
可能把 32 MP 盖上来这件事，期间相册里一直是补光状态。窗口定 4 分钟是因为实测最坏 2~3 分钟
（3.1.65 前是 10 分钟，本身不慢，但容易被读成"补光要等 10 分钟"，所以按实测收紧）。

单张最多重补 3 次（草稿 → 32 MP → 可能的 HDR 合并后再一次）。监视在一个共享线程上轮询
所有待守照片，所以连拍时每张都有自己的监视、互不阻塞，也不占补光线程。

真机连拍 5 张（10:42:59~10:43:01）把整条链走通了：前两张补在小稿上，被相机覆盖后各自重补一次；
后三张直接吃到 32 MP，无事可做。

```
10:43:08 baked IMG…104259.jpg    2371547 B   ← 4 段头，小稿
10:43:15 baked IMG…104259_01.jpg 2338644 B   ← 4 段头，小稿
10:43:24 baked IMG…104300.jpg   13924488 B   ← 6 段头，32 MP
10:43:27 IMG…104259_01.jpg changed on disk (2338644 -> 14389039 B), … filling again
10:43:28 baked IMG…104259_01.jpg 13951116 B, peak gain 1.39
10:43:31 IMG…104259.jpg changed on disk (2371547 -> 14633602 B), … filling again
10:43:33 baked IMG…104259.jpg   14186693 B, peak gain 1.36
10:53:09 stopped watching IMG…104259.jpg,    1 rewrite(s) after the fill
10:53:17 stopped watching IMG…104259_01.jpg, 1 rewrite(s) after the fill
10:53:25 stopped watching IMG…104300.jpg,    0 rewrite(s) after the fill
```

5 张成片全部 4928×6560、MPF 两帧可解码（`tools/mpf_check.py` 5/5 ok）；亮度也一致
（均值 160.9~162.6、脸区 149.9~150.9），两张重补片正落在区间中间——说明重补真的把同样的
增益贴了回去，不只是重新编码。

云端请求是串行的：5 张各 5~8 秒，全部补完约 40 秒，每张一个独立 `requestId`，答案不串。

**窗口收到 4 分钟后的真机复核（3.1.65 / 591，13:56:17 人像前置）**：

```
13:56:17  快门
13:56:24  baked 2014052 B in 673 ms, peak gain 1.52       ← 4 段头，12 MP 稿，快门后 7.7 s
13:57:32  changed on disk (2014052 -> 14843931 B)          ← 大稿，快门后 75 s
13:57:34  baked 14405827 B in 1340 ms                      ← 6 段头，32 MP，2 s 内补回
14:00:26  stopped watching …, 1 rewrite(s)                 ← 登记 13:56:24 + 4 分 02 秒
```

出片时间与「7~11 秒」一致；`stopped watching` 比 `WATCH_MS` 多 2 秒，是 2 秒轮询的粒度。
成片 `mpf_check` ok：帧 0 `5768368 B @0`（4928×6560）、帧 1 `457454 B @5768368`（2464×3280），
尾部 8180005 B 与日志里 `keeping 8637459 B of extra frames` 对得上（457454 + 8180005）。

**第一次没写成也要登记。** 回写失败有三种：文件正被相机写（`grew from … to …`）、读到半张图
（`not whole`）、上传帧和落盘帧对不上（`aligns` 不过）。前两种等下去就会好，所以 `bake()`
即使 `apply()` 返回 -1 也把照片登记进监视列表，并把当前尺寸记为「已处理」——下一轮只在相机
再写一次时才动手，不会反复读一张正在写的大文件。`apply()` 由监视调用而失败时同理。

`complete()` 仍然保留，但它现在的作用是**不写半张图**：`apply()` 在写入前先问一次，
若 MPF 指向的帧还不在文件里就跳过，等下一轮。离线校验过 `work/` 下 118 张真机成片全部
通过（0 误判），而同一张截断成「只写完主图」「写到扫描中间」都会被拒。

### 只回贴光照的理由

云端是**生成式重渲染**：同一张脸会被去眼镜、磨皮、微微改脸型。成片 32 MP 的细节本来就在，
不该被 2 MP 的重绘结果替换，所以只取它的「光」，结构/颜色/分辨率全部留着原来的。

### 元数据必须整段搬，不能只搬 Exif

只拼 APP1（Exif）会丢掉：XMP、ICC（两段）、以及 OPPO 的 **两段 APP4「QTI Debug Metadata」（约 70 KB）**。
成片文件头必须按原顺序整段回贴。只搬 Exif 时的产物还会多出 JFIF APP0 和第二段 APP1（编码器自带 +
我们拼的），部分解析器取第一段就乱了。

`FillLightBake.metadata()` 收集 SOS 之前所有 `APPn` / `COM` 段，`imageData()` 找到**第一个非头部段**
（DQT/SOF/DHT…）作为拼接点，把编码器自己的头部全丢掉。

> 踩过的坑：`imageData()` 最初把「不是 SOS 的段都当头部跳过」，于是 DQT/SOF0/DHT 全被切掉，
> 回写出来的文件任何严格解码器都打不开（PIL 直接 `UnidentifiedImageError`），而日志里 6 段元数据
> 看着"完全正常"。现在写盘前有 `verify()`：bounds 必须等于原图尺寸、SOF/ DQT 必须在 SOS 之前、
> 文件必须以 `FFD9` 结尾，任一不满足就不写，照片保持原样。

### JPEG 质量：95 → 97

32 MP 下 q95 是肉眼可测的软化。用「边缘像素 laplacian 能量比值」量化（`tools/compare_bake.py`）：

| 质量 | 相对原图细节能量 |
|---|---|
| q90 | 0.817 |
| q95 | 0.892（旧版回写后的整体实测 0.918） |
| q97 | 1.045（≈无损，>1 是振铃噪声） |

代价是体积：6.3 MB → 8.5~9.2 MB（原图 16.5~17 MB）。q97 下成片仍是 4928×6560，APP1 原段 11671 B 一字未动。

### 一次快门只算一次

旧的去重是 `alreadyRelit()`——拿「目录里 mtime 最新的 IMG」和「上次回写过的文件名」比对。
它有两个致命问题：相机把 mtime 写成快门时刻、而回写又把 mtime 刷成「现在」，于是连拍第二张
必被误判；而且它按目录猜文件，本身就不该存在。

现在去重发生在**文件名**这一层，`FillLightSave.claim()`：按绝对路径记账，5 分钟窗口内同一路径只放一次。
相机对同一张公告两次、或补光写完又被 `watch()` 触发，都不会变成第二次上传。

### 对齐检查（防贴错图 / 镜像）

回写前把「上传帧」和「磁盘上那张片」各降到 64 格算 Pearson 相关：
- ≥0.90 直接过；
- 不达标就试左右镜像，镜像更好且 ≥0.90 → 增益场转 180°（`Gain.flip()`）再贴；
- 两个都不达标 → 判定文件不符，**不写**。

实测前摄成片与上传帧直接相关都过（同向，没触发镜像分支）。

另有两道更硬的门：

- `apply()` 写盘前再读一次 `photo.length()`，与刚开始读到的长度不一致就**放弃**——
  说明相机正在往同一个文件写，不能覆盖；
- `verify()` 校验尺寸/SOF/DQT/结尾 `FFD9`，`framesSane()` 校验 MPF 每帧偏移。

### 已验证 / 未验证

| 项 | 状态 |
|---|---|
| 云端往返 + 图回来 | ✅ 496 KB ~ 576 KB，5~9 秒 |
| 回写成片（32 MP、只提亮、眼镜保留） | ✅ 峰值增益 1.15~1.33 |
| EXIF / ICC / APP4 厂商段 | ✅ 整段原样回贴（除重编码必变的 DQT/SOF/DHT） |
| 人像模式补光 | ✅ 连拍两张各自独立补光（21:51:09 / 21:51:12） |
| 照片模式补光 | ✅ 21:53:16，含实况 |
| **实况照片（MP4）完整** | ✅ box 链 `ftyp+moov(2轨)+free+mdat` 总和恰好等于尾部长度，零残字节；XMP 目录等式自洽 |
| MPF 偏移平移 | ✅ `tools/mpf_check.py`：两帧/多帧全部 `FFD8` 起点、可解码、不越界 |
| 哈苏超清 / 专业 / 理光 GR | ✅ 显式跳过，成片字节不动 |
| `watch()` 二次补光 | ✅ 连拍 5 张全程验证：前两张补小稿 → 被 32 MP 覆盖 → 各重补一次（`1 rewrite(s)`）；后三张直接吃 32 MP（`0 rewrite(s)`） |
| 4 分钟守视生命周期 | ✅ 3.1.64 的 5 张按登记时间 +10 分钟准时退出（当时窗口 10 分钟）；3.1.65 / 591 复核：13:56:24 登记 → 14:00:26 `stopped watching`，+4 分 02 秒，`1 rewrite(s)` |
| 连拍不串答案 | ✅ 5 张 5~8 秒串行，5 个独立 `requestId`，亮度/结构均一致 |
| 大稿早到时不白补 | ✅ 09:15:26 / 10:29:23 两张：补光直接落在 32 MP（6 段头），一次云端、一次回写，之后文件不再变 |
| 中间稿能否被预判 | ❌ 12 MP 稿自洽（`draft_28.jpg` PASS，尾部 173466 / 声明 173388），判据原理上无效 |
| 大稿延迟 | ⚠️ 不固定：空闲时十几秒，队列忙时 2~3 分钟（关不关 25MP 都一样，`4928×6560`） |
| `complete()` 防半张图 | ✅ 离线 118 张零误判、截断样本全拒 |
| 前置镜像 | ⚠️ 代码有自动判定，实测未触发 |

### 仍待办

- `MIN_PEAK = 1.03` 的低增益跳过：云端与相机判断一致时不重编码，样本里没触发过；
- 版本号 3.1.64 / 590，稳定包 zip 与 git 提交。
