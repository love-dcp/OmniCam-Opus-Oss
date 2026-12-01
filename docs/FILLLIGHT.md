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
- 前置取景有人脸时左上角出现「人脸补光」胶囊，人脸框正常绘制

## 成片链路：当前覆盖不稳定（未完成）

`FormatConverter.getDataFromHardwareBuffer` 是调色板（`MasterStill`）同款 JPEG 出口，但实测**不是每条成片都经过它**：

| 场景 | hook 是否收到帧 | 落盘尺寸 |
|---|---|---|
| 照片模式（前置自拍）16:03 | 否（无任何日志） | 4928×6560（32 MP） |
| 人像模式（前置）16:04 | 是，两次 `still 3076x4096` | 4928×6560（32 MP） |
| 后置 16:06 | 否 | 4928×6560（32 MP） |

- 收到帧时引擎工作正常：15:59 那次 `face=0.49 scene=0.58` → `fill applied lift=0.05 in 1559 ms`。
- 但落盘文件是 32 MP，而 hook 拿到的是 3076×4096（12.6 MP）。两者尺寸不一致，说明该出口拿到的是中间/预览副本，**成片是否被补光无法用尺寸对上**。
- `FillLightEngine.MAX_PIXELS = 25 MP`：真拿到 32 MP 帧会直接跳过（日志 `frame too large`），避免 `int[32M]` 约 128 MB 的分配。

结论：胶囊（拍前决策）已完成；成片补光只覆盖部分模式，且缺少一条能与落盘文件对上的证据链。下一步二选一：

1. **先查清出口**：确认 32 MP 成片由哪条路径产生（APS 原生编码 / live photo 组装），找能拿到最终 JPEG 字节的 Java 入口；注意 `JpegOLiveCreatorImpl` 之后替换字节会破坏 MPF/实况照片结构。
2. **改在管线内做**：补光本质是径向增益，放在 GL/YUV 阶段（模块已有 `hook_yuv_*` 原生钩子）可以零内存代价、且天然对成片生效。

## 已知代价

- 补光在相机线程同步跑：12.6 MP 约 1.5 s。只在真正需要补光时发生；不需要时 `render` 在测量阶段就返回 null。
- 强度只有默认值 60，设置页暂无滑杆。
