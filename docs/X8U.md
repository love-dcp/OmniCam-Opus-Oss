# Find X8 Ultra（PKJ110）适配

> **⚠️ 测试机是临时 root，禁止硬重启。** `adb reboot` / 关机再开机 / 长按电源重启都会掉 root，KernelSU 不再启动，`post-fs-data.sh` 不执行，本模块的全部绑定（含 `filters_lut` 四个 HLG 表）失效，`su` 也一起没了。需要重启只能用软重启，例如 `su -c 'stop; start'`。掉 root 后只能手动重跑临时 root 流程恢复。
>
> **刷完模块也不用硬重启**：软重启只重启用户态，**不会**重跑 init 的 `post-fs-data`，所以它既不掉 root、也刷新不了模块目录里的绑定。`customize.sh` 和模块卡片的“执行”按钮会进入 init 的全局挂载命名空间，运行 `apply-now.sh`：停相机与 `vendor.camera-provider` → 完整重放 `post-fs-data.sh` 与 `post-mount.sh` → 同时校验真实内容和 SELinux 标签；任一步失败都保持相机关闭。手动执行时可用 `sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh`，`--check` 只读。Hook 代码走已安装的 `local.jiege.camera`，`adb install -r` + 强停相机即可。**X8U 不得用硬重启兜底。**

一套模块、一个 APK 同时服务两台机器：**PMA110**（Find X9 Ultra，相机 7.006.103，`docs/MODULE.md` 里所有结论的机器）与 **PKJ110**（Find X8 Ultra）。X8U 侧的数据与补丁来自 **OmniCam Muse 的 X8U 移植（r580，`bisect-livecolor`）**，那一套已在同一相机栈上实测通过；这里只搬模块机制，不改 X8U 的实现。

## 设备识别

`post-fs-data.sh` / `post-mount.sh` / `service.sh` / `hook/common/DeviceProfile` 用同一套探测顺序，改一处必须四处同改：

1. `ro.product.vendor.model`、`ro.product.vendor.name`、`ro.product.model`、`ro.product.name`、`ro.product.odm.model`、`ro.product.odm.name`、`ro.product.bootimage.model`、`ro.build.product`、`ro.build.display.id`、`ro.oplus.version.my_manifest`，再看 `ro.product.vendor.device`、`ro.product.device`、`ro.product.odm.device`、`ro.product.odm.vendor.device`、`ro.vendor.oplus.device`，命中 `PKJ110` / `PMA110` 即定。
2. 都没命中时看 ISP 调校文件名：`com.qti.tuned.lighthousemain.bin` → PMA110，`com.qti.tuned.zfmain.bin` → PKJ110。
3. 仍不确定时按 **PKJ110** 处理（模组文件一律不挂）：少挂只丢功能，挂错会让相机的 BasicTone 整体起不来。

关键点：**机型名不在 `ro.product.device` 里**。PKJ110 的 `ro.product.device` 是 `OP5DD3L1`，`ro.product.odm.vendor.device` / `ro.vendor.oplus.device` 为空，先探 device 会静默落到 ISP 回退分支。实测：`ro.product.model=PKJ110`。

## 两个 profile 各挂什么

| 项目 | PMA110 | PKJ110 |
|---|---|---|
| 相机配置 | `payload/` 六份（含 `oplus_camera_config`、aps、decision json） | `payload_pkj110/` 三份（`camera_unit_config`、`camera_unit_feature_config.protobuf`、`oplus_camera_algo_switch_config`） |
| 加密的 `oplus_*` 配置 | 明文覆盖 | **保持原厂**（容器只由 `libOplusStringJNI.so` 解，明文不通用） |
| 音频策略 | `payload/audio_policy_volumes.xml` | 跳过（按 PMA110 原件生成） |
| ISP 调校 | `com.qti.tuned.lighthouse{main,wide,tele}.bin` | 跳过（X8U 是 `com.qti.tuned.zf*`，逐传感器曲线不同） |
| gamma 三件套 | 绑定 | 跳过（同上） |
| `meishe_lut` | 合并 | 合并（目录合并，原厂条目保留） |
| `basictone` | 整个 `x10_basictone/` 合并 | 只合并调色盘那一半（`palette/` + 四份 `SimTool_*Palette*.ini`） |
| 专业视频 ISZ 行 | 开机 awk 打补丁 | 跳过（改用 Muse 的库补丁，默认关） |
| OpenGate 行 + UI layer | 插入并挂载 | 跳过（X10 传感器布局 + 针对 X9U UI layer 的补丁） |
| `/odm/lib64` 算法库 | 绑 `libAlgoInterface` / `libmsnativefilter` / BasicTone 路由 | **保持原厂**，并主动摘掉上一次留下的绑定 |
| 25MP 解禁 | 六份放宽副本 | 只放决策树副本 |
| 200MP 人脸门禁 | 决策副本 | 跳过（X8U 没有 200MP 读出） |
| 原生补丁 | — | CAF ubsan、EIS 配置、ISZ 库（opt-in） |

### BasicTone 路由库为什么搬出 `system/`

`system/` 树由 Hybrid Mount 在 `post-mount.sh` 之前无条件覆盖到 `/odm/lib64`，没有按设备分流的机会。原先 `module/system/odm/lib64/libBasicTonePhoto.so`（`tools/basictone_router` 构建的路由库）会落到 X8U 上，把 X9U 的两个后端按原厂名铺开——Muse 的实测结论是：X8U 上 X10 后端能让相册调色盘出图，但大师成片的 look 失效（同一场景 meanSat 0.6011 对原厂 0.0647）；X9U 的 `libAlgoInterface` 落到 8 KB 路由桩下面还会让预览管线卡死。

现在这三个库都在 `payload/lib64/`，`post-mount.sh` 按 profile 逐个绑：PMA110 绑路由库和两个后端；PKJ110 只动 BasicTone，把 X10 后端绑到原厂名，算法库保持原厂。

`libBasicTonePhotoX9/X10.so` 这两个名字原厂没有，靠 `system/` 覆盖落下去其实不会顶替原厂库，所以严格说留在 `system/` 也算安全。搬走是为了同一个理由不留例外：`system/` 覆盖没有设备分流的机会，X8U 上 `/odm/lib64` 平白多出两个 X9 后端只会让排障时看错（`Diagnostics` 正是遍历这个目录）；而且 Hybrid Mount 的目录布局和 mountify 的上移行为都要额外兼容。现在 `module/system/` 已不存在。

X8U 默认绑 X10 BasicTone：原厂 `libBasicTonePhoto.so` 里没有调色盘实现，拍照时 `X10FilterPort` 已经把 `aps_algo_color_palette` 插进请求（日志 `palette capture algorithm added`），但成片那一趟 `BasicToneProcessNext` 拿到的是 `iPaletteFlag = 0`，影调/饱和度永远进不了 JPEG；换成 X10 后端后同一张测试照从冷灰变暖、木纹分离出来。`persist.omnicam.palettebt` 由 `post-fs-data.sh` 首次安装时置 1，之后不再改动用户的值。Muse 当年测到的"绑了 X10 大师 look 就废"（上面那组 meanSat）是 LMT 文件名不匹配造成的，补齐 `LMTPhotoLut*` 并加名字映射后两个模式已经共存：调色盘成片出颜色，大师 Portra 也照样烘焙（见下一节）。调色盘在大师模式有自己的入口（模块自绘的圆钮，见文末「大师模式调色盘入口」），与照片模式各自独立，两边互不影响。改回原厂：

```sh
setprop persist.omnicam.palettebt 0
sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh   # 停相机、重绑、校验、拉起 provider
```

属性名必须 ≤31 字符（`PROP_NAME_MAX`）。`apply-now.sh` 的 `--check` 会把 palette 后端和属性一起报出来。

### X10 后端下大师成片会闪退（已修）

绑了 X10 后端之后，大师模式拍照几秒后相机 SIGSEGV。tombstone 指得很准：

```
#00 BasicTone::readLMTLut(int, int)+3996   <- null path
#01 BasicTone_OGL::loadContext(...)+4220
#02 BasicTone_OGL::processCore(...)+1432
#03 libjiege_native.so   (gr_basictone 的 LMT 改写)
```

`gr_basictone.cpp` 会把 `BasicTone` 对象的 LMT 目录（`+0x008` 的 256 字节缓冲）改指到大师烘焙目录，里面只有 `LMTLut0..5`；X10 这版库按**另一个名字** `LMTPhotoLut0..3` 去开。名字对不上时它的 `readLMTLut` 不像 X9/X8 那两版那样容错：先是被 `master_color.cpp` 的路径钩子兜到原厂 `lmt/` 下——那里也没有这个名字，于是拿 null 去读，崩溃。补齐 `lmt/LMTPhotoLut*` 之后不崩了，但成片仍然没有 look：路径钩子把请求兜到了原厂那份**未烘焙**的表，等于用原片色调出图。

最终是三处一起改：

1. `post-fs-data.sh`（PKJ110 + `palettebt=1`）把 `payload/x10_basictone/lmt/SCLut0..8` 和从原厂 `LMTLut0..3` 复制来的 `LMTPhotoLut0..3` 合进 `/odm/etc/camera/basictone/lmt`——`LMTPhotoLut` 与 `LMTLut` 四个文件 md5 完全相同，所以不重复打包。
2. `master_color.cpp` 的路径钩子新增 `LMTPhotoLutN → LMTLutN` 映射（N 不存在时落到 `LMTLut0`），把烘焙表真正交给 X10。
3. `gr_basictone.cpp` 在大师帧改写目录前，用硬链接把 `LMTLut0..3` 发布成 `LMTPhotoLut0..3`，作为路径钩子不在链上时的兜底。

改完之后：大师模式拍照不崩，成片带 Portra look；调色盘的影调/饱和度也仍然进成片。

### X8U 的原生补丁（来自 Muse，按库指纹选择）

`post-fs-data.sh` 用**即将被替换的那个 stock 库的 md5** 选 payload，不看 build 字符串：ColorOS 小版本会重链相机栈，把旧 ABI 的补丁挂上去会让 `ChiHwConfigWrapper::Create` 把未映射地址交给 CFI，provider 直接 SIGSEGV。

| 补丁 | payload | stock md5 命中 | 作用 | 默认 |
|---|---|---|---|---|
| `com.qti.stats.caflogicaldriver.so` | `payload_pkj110*/lib64/` | 17.0.0 / 17.0.1.201 同点 | 2X→3X/6X 裁剪减法下溢，避免 ubsan abort 打死 provider | 开 |
| `oplus_eis_camera.vcfg` | `payload_pkj110/etc/` | 同上 | 6X 预览下半部竖条纹 | 开 |
| `libextensionlayer.so` | `payload_pkj110*/lib64/` | `6af236b1…`（17.0.0）/ `36d10228…`（17.0.1.201） | 专业视频传感器内变焦 | **关**，`touch enable_native_isz` 打开 |

单项回退：`disable_caf_ubsan_fix` / `disable_eis_config`；强制指定 payload：`force_pkj_payload` 里写 `17.0.0` 或 `17.0.1.201`。指纹不认识时一个都不挂，`bind.log` 记 `no payload matches this camera stack`。

## 功能在 X8U 上的状态

| 功能 | X8U | 说明 |
|---|---|---|
| GR 模式、水印、快门声 | 可用 | `gr_basictone.cpp` 两种 LMT 装载入口都钩：`loadLut(CamMode)`（7.006.103）与 `loadLut(CamMode, const char*, bool)`（X8U 导出的那个），有哪个钩哪个 |
| POP 模式、资源、鱼眼 | 可用 | 决策树走下面那条重定向 |
| POP 滑杆进成片 | 可用 | X8U 的 `/odm` 决策配置是加密容器，`pop_path_remap.cpp` 把 `files/pop_port/` 里的明文副本（X8U 自己的文本 + POP 分支）顶上去 |
| X10 滤镜与调色盘 | 预览可用 | 成片调色依赖 BasicTone 后端，见上面的 `persist.omnicam.palettebt` |
| 大师色彩 | 可用 | 走原厂 LMT 读取路径；风格插件是纯计算，与设备无关 |
| 大师 LUT 槽 / 对比度 | **不提供** | 槽挂在 X9 后端的类布局上（`+0xd48` / `+0xd50` / `+0xd58`），X8U 用原厂后端，写错布局会改坏表；Java 与 native 两侧都按设备跳过 |
| 大师颗粒（成片） | **可用**（引擎补丁） | 原厂 X8U 引擎只在几个写死的原厂滤镜名上开 Meishe 颗粒字段：`setMesheFilterParam` 读到 `filter_grain_amount` 后按名分发，命中 `p4_1.cube.rgb.bin` / `DL_C_R3_80.bin` 这类名字才写 `+0x40=enable` / `+0x44=amount`；「标准」（空名）永远不写，紧接着 `doFilterProcessV2` 又把这个空节点整段跳过，所以滑块只在预览里动。`tools/patch_algo_interface_pkj110.py` + `algo/grain_x8u.S` 把原厂库改成三个跳板：负值标记（app 对无原厂颗粒的拍摄发的）取反后按原厂分发的写法写进结构；空名拍摄再进一次原厂胶片名用的配方块（`0x18eb8f0`，读 `filter_grain_type` / colour ratio / highlight / midtones / shadows / roughness 并推给效果器），所以标准拿到的配方与黑白、Portra 一致；空节点改为进处理入口。产物 `payload/algo/libAlgoInterface_pkj110.so`，由 `post-fs-data.sh` 的 PKJ110 段按引擎 md5 钉住绑定（原厂或本包自身 md5 都认），`disable_grain_engine` 可关。实测标准 + 100/70：平坦区噪声 sd 0.75 → 2.04（只写 enable+amount 时），补齐配方后见同日记录 |
| MONOPAN 50 / 迫冲 | **可用（黑白）** | 黑白原在 X9 后端的 Post 槽里（`master_lut_slots.cpp`），X8U 不装这套槽，所以这张表过去是恒等的，滤镜出来是彩色。现在 `tools/bake_monopan_luts.py`（沿用 Muse 的做法）把「亮度 + 轻主曲线」直接烘进 `JG_MONOPAN50*.cube.rgb.bin`，预览与成片走原厂 LMT 路径即得黑白；X9U 上 Post 槽对已灰的表只做中性往返，主曲线留下。**关键坑**：相机读的是相机数据目录 `files/pop_port/meishe_lut/` 里的副本（`pop_path_remap.cpp` 重映射），只改 `/odm/etc/camera/meishe_lut` 不会生效，必须让 `service.sh` 重拷（开机）或手动同步；2026-12-03 实机：取景器黑白，成片色度 1.31/0.84（彩色时 24/42） |
| 物理柔光 | **待实机确认** | Muse 在 X8U 上走 `MsRenderHDRHostBuffer`（`SMsHostBufferInfo`）；`SMsEffectParam` 的 +0x48/+0x4c 两版一致 |
| 哈苏超清模式 + 滤镜/调色盘 | **滤镜可用（照片模式式卡片），预览与成片都带色；调色盘暂无入口** | `HighPixelSupport` 答 `com.oplus.camera.hasselblad.super.definition.support=true` 把入口放出来（X8U 原厂是 false），`HighPixelEffects` / `PaletteFeatureSwitch` 补滤镜行与调色盘；实机模式栏出现「哈苏超清」并显示 5000 万像素。滤镜入口短按改为模块自绘行（卡片+五点，见文末第五轮），冷启首点即出、取景画面左右滑切换、点画面或再点入口收起；切模式再切回也能再打开。成片靠 `HighPixelCaptureFilter` 往请求 tag 写 `mbFilterOpen`/`mFilterType` 并补 `aps_algo_filter` 段（第七轮），实机确认黑白滤镜出的是真黑白、分辨率仍 8192×6144；调色盘（palette 管线）那条路径尚未验证 |
| 放宽 25MP | 可用 | 只放决策树副本（两份 HybridRaw 计划去掉 ISO/温控/运动/连拍否决） |
| 哈苏超清 200MP 门禁 | **不提供** | X8U 没有 200MP 读出；设置页已隐藏，`service.sh` 不投放 |
| 移轴模式 | **可用（入口 + 成片模糊）** | `payload_pkj110/camera_unit_config` 实际带 7 行 `tilt_shift_mode`（与 X9U 同款，池索引已重映射），feature protobuf 也有 `com.oplus.camera.feature.tilt.shift`，所以入口只需要把特性标志打开：2026-12-03 已从 PMA110 分支里挪出来，`mode_data.db` 重建后出现 `tiltShift`（id 24，rank 13），取景有移轴模糊带与调整手柄。**成片模糊另做**：反汇编确认 `libAlgoInterface.so` 的 `tiltSiftLoadLib` 要 `dlopen("libCaptureBokeh.so")`，而本机 ODM 没有这个库，`gTiltShiftLib` 永远是 NULL（原厂一拍移轴照就 SIGSEGV 在 `tiltShiftProcess+884`）。3.1.92 起改为**成片后处理**：`TiltShiftSave` 在保存队列等到文件完整后，用 `TiltShiftBlur` 在照片上画清晰带（四趟盒滤波 + 掩码混合），元数据与尾部帧经 `common/JpegFile` 原样搬回。详见 `docs/TILT-SHIFT.md` 第 7、8 节 |
| 专业视频 OpenGate | 可用 | `OpenGateX8u`：`q9.g.p()` 恒答真让入口进配置，`getSupportedList` 在分辨率行末尾补 `video_size_open_gate`；实测 3072x4096，与 Log 可共存 |
| 专业视频 Log LUT | 可用（含直出烧录） | `LogLut` / `LogLutDirect`（r580 版）：LUT 药丸、面板、自定义 cube 导入都在；直出开 → LUT 合进成片，直出关 → 平灰 Log，4K 与片门全开都一样。见下节 |
| 相册编辑片门全开视频 | 可用 | `VideoEditorOver4k`：摘掉相册「长边 > 3840 不给编辑」那道门，导出再按片段原尺寸 3072×4096 出片。相册 17.24.84 实机通过，见 `docs/VIDEO_EDITOR_OVER4K.md` |
| 快门声强制流 | 降级 | `audio_policy_volumes.xml` 按 PMA110 原件生成，X8U 用原厂响度 |
| AI 灵感构图 | 可用（要先开三道门） | 相机 7.006.352 的授权表里没有 `ai_composition` 这一行，模块不加载、入口不出现；`AiComposition.installGates` 补上后照片模式立即进入构图引导，云端建议已实机出框。见下节 |
| 快启键、快捷 EV 尺、水印、相册 | 可用 | 纯 Java/Kotlin 与云端能力 |
| 自然模式 | 可用 | 走符号/指令扫描，Muse 在 X8U 上另加属性镜像已验证 |

### 专业视频的「录制效果直出」：它决定的是烧不烧 LUT，不是能不能录

2026-11-28 在 7.006.352 / PKJ110 上把这条链路逐段量了一遍（同一机位、同一颗 2383lumix LUT、每段只改一个变量，取画面中心区域算饱和度）：

| 条件 | 分辨率 | 饱和度 | 结论 |
|---|---|---|---|
| 4K + Log，直出开 | 2160x3840 | 74.2 | LUT 烧进成片 |
| 4K + Log，直出关 | 2160x3840 | 27.4 | 平灰 Log |
| 片门全开 + Log，直出开 | 3072x4096 | 70.4 | LUT 烧进成片 |
| 片门全开 + Log，直出关 | 3072x4096 | **29.8** | 平灰 Log |

四条都成功落盘。所以**片门全开与 Log 是可以共存的**，直出开关在两条分辨率上都说了算。

### 取景框亮度优化：链路通，但本机没有可见效果（2026-12-02）

设置页「交互体验 → 取景框亮度优化」（`VIEWFINDER_HDR`，`ViewfinderHdr`）。这是 Opus 自己加的功能，Muse 没有。设计意图：相机把取景层标成 `HDR_EDR`（type 8），命中 `CameraPreviewEdrStrategy` 的 `cameraPreviewMaxNit` 上限；钩子把它改成 `HDR_IMAGE`（type 1），让取景走相册图片那套默认 EDR 策略，高光不受相机上限压着。

实测（3.1.72，7.006.352）：

- 链路全通：设置写入 `module_settings.xml` → 相机进程读到 `true` → 钩子安装 → `OplusEdrUtils.setEdrFlags` 被拦，日志 `setEdrFlags type=0x80000`（进来的就是 HDR_EDR，会被改成 HDR_IMAGE）。
- **但效果为零**：开/关两种状态下 `SurfaceControl.setExtendedRangeBrightness` 的 `desiredRatio` 都是 5.0，`currentBufferRatio` 爬升曲线一致。`HdrTransformPreview.tolerance` 置 `-INF` 让变换逐帧跑确实改变了缓冲区内容（截图直方图整体下移，mean 91→55），但面板实际输出没变，肉眼看不出差别。
- 结论：这个版本上 EDR 比例不取决于 `setEdrFlags` 的 type 位（或两条策略在同一条件下给出同一个 5.0），**开关在本机是空转的**，保留但默认关。

**3.1.74 追查：亮度到底是谁算的（反汇编结论）**

- `setExtendedRangeBrightness(currentBufferRatio, desiredRatio)` 的值由相机 app 自己算：`mn.f0`（"PreviewHDRControl"）→ 目标值来自 `mn.f0.d()` → `BaseMode.V9()`（照片）/ `qm.r0.V9()`（视频，`u2` 时）→ `CameraConfig.i(1.0f, "com.oplus.camera.preview.hdr(.video).brightness.ratio")`。
- 厂商配置 `oplus_camera_config` 里这两个值**写死为 5**。X8U 的 `oplus_camera_config` 是加密的，模块的 post-fs-data 对 PKJ110 只绑 `camera_unit_config` / `camera_unit_feature_config.protobuf` / `oplus_camera_algo_switch_config`，**不绑 oplus_camera_config**，所以改配置文件这条路不通，只能走 Java 钩子。
- **flags 的 type 位完全不参与这条计算**——这就是 flags 转换永远不改变亮度的原因。之前的设计假设（策略由 flags 选出并决定比例）在 7.006.352 上不成立。
- 修法（3.1.74）：`ViewfinderHdr` 里追加 hook `BaseMode.V9()` 与 `qm.r0.V9()`，返回值低于 8 时抬到 8。注意两个实现都要钩（`invoke-virtual` 按对象分派，只钩基类拦不到子类覆写）；且必须用 `Symbols.get().loader().loadClass()` 加载，`Class.forName` 走模块 classloader 会 `ClassNotFoundException`。
- 实测：`desiredRatio` 从 5.0 变 **8.0**，请求层生效；但面板输出肉眼仍看不出变化（可能被系统 EDR 策略或当前亮度状态封顶，也可能场景里没有超过 SDR 白的高光）。开关保持默认关。
- 教训：Hook 相机 app 的类一律用 `Symbols.get().loader()`；`hookAllMethods` 返回 `Set<Unhook>`，取计数要 `.size()`。

**重要教训：模块偏好文件的真实位置与 root 编辑陷阱**

- 模块设置不在 `/data/data/local.jiege.camera/shared_prefs/`，ColorOS/LSPosed 把它重定向到 `/data/misc/apexdata/5948a477-a1d3-4b8c-9e9e-1604a9e4e79a/prefs/local.jiege.camera/module_settings.xml`。
- **用 root `sed -i` 改这个文件会把 SELinux 标签从 `lsposed_file:s0:c53,c256,c512,c768` 打回无类别的 `s0`，LSPosed 就读不到了，相机端全部回退默认值**（症状：文件明明写着 `true`，相机日志 `check viewfinder_hdr=false`）。要改开关，必须走设置 app 的 UI 让它自己写；如果非要在文件层面改，改完要用 app 再写一次恢复标签。

### 片门全开只覆盖 1×/3×，6 档和 60fps 都没有 Log 管线（2026-12-02）

OG 走物理单摄会话，原厂只放超广、主摄、3× 三颗（`docs/MODULE.md` 的「专业视频 OpenGate」一节）。`OpenGateLenses` 在画幅为 `video_size_open_gate` 时关掉 `ZoomConfig.ultraTele`，于是变焦条上的 6 档**没有超长焦可切**，落到 3× 传感器上做 2 倍数码裁切——日志 `OCAM_ZoomSeekBar: initZoomPointMap, supportUltraTele: false ... clickPoints [1.0, 3.0, 6.0]`，之后所有 AF 统计都挂在 `[cam4/...]`，而物理相机 4 就是 3× 长焦。

拿 ffmpeg 逐段解出来的编码事实：

| 规格 | profile / pix_fmt / 色彩 | 暗部 p1 | 结论 |
|---|---|---|---|
| OG 1× 30fps，直出关 | Main10 / yuv420p10le / BT.2020 / HLG | 46 | 平灰 Log |
| OG 3× 30fps，直出关 | Main10 / HLG | 45 | 平灰 Log |
| OG 3× 30fps，直出开 | Main10 / HLG | 34 | Log + LUT 烧录 |
| OG 6× 30fps | **Main / yuv420p / BT.709（8bit）** | 16 | 普通视频，无 Log |
| 4K 6× 30fps | Main10 / HLG | 49 | 有 Log |
| OG 1×/3×/6× 60fps | **Main / yuv420p / BT.709** | 22 / 73 / 103 | 全部 8bit，Log 没生效 |

两点结论：

- **6 档在 OG 下是数码变焦，糊是必然的**，不是对焦问题。实测 `[cam4] truePhysicalDistance 2827`（2.8 m）说明画面是实时的，只是 3× 中心裁掉 1/4 再放大 2 倍，细节只剩四分之一。档位保留，不做隐藏。
- **60fps 与 Log 互斥**，OG 与 4K 都一样，选 Log 录出来仍是 BT.709 8bit；想要的平灰 Log 只能用 30fps（或 24fps）配 1×/3×。

因此 `LogVideoModel.e()` 那条 `LOG_LENS_CUTOFF = 5f` 的档位门**确实触发了，但什么也改不了**：实机日志是 `pref_log_video_key reported as off at zoom 6.0 (stock on)` → 切回 1× 打 `reported as on at zoom 1.0 (stock on)`，说明 `Zoom.updateZoom` 与 `e()` 都正常挂钩（顺带纠正：这一版原厂返回的是 `on`，不是早期记录的 `off`）。然而右上角仍显示 `OG·30·Log`，成片也仍是 8bit BT.709——那个角标和编码管线都不读这条 pref。所以 6× 下"选了 Log 却是彩色"是硬件管线的限制，不是软件开关漏了。留着它只对旧版本有意义。

挡住这件事的有三处，都是实测出来的：

1. **原厂 type1 录制器存不出 Log 视频。** 把整个 LogLut 钩子关掉（`persist.omnicam.loglut=0`）再录 Log，取景器跑满全程，停录后 `DCIM/Camera` 什么都没有；换成钩子强制走的 type2（App MediaCodec）就正常落盘。因此 `LogLutDirect.wantsDirectAppCodec()` 不再把"直出开"和"选了 LUT"作为前置条件——**只要 pro video + Log，就走 type2**，直出只决定要不要把 LUT 合进帧。
2. **监看与成片必须分成两件事。** 一开始把「直出关」当成「预览也不许有 LUT」，于是拨掉直出预览就变平灰——但 X9U 上的语义是**取景器照样显示滤镜颜色、只有成片是灰的**，否则 Log + LUT 就没有监看意义了。现在 `requestedPreviewLutIndex()` 由 `persist.omnicam.loglut.preview` 决定：默认 `monitor` 不管开关都返回索引；`switch` / `off` 是旧行为和全关，实机二分用，改完 `setprop` 再 force-stop 相机即可。片门全开录的确实是监看那条 4:3 流，但真正把颜色带进成片的是下一条。
3. **编码器渲染器手里握着上一次的 LUT。** `VideoOutputRenderer` 的 LUT 索引是选 LUT 时推给它的，拨开关不会清。`onDrawFrame` 里补了一条：直出关时把索引打回 0 并让 `Lut3dDataManager` 清表，而且这条**不再和预览策略共用判断**——之前两者共用一个谓词，正是"一关直出预览就变灰"的来由。
4. **直出开时成片比 Log 暗一档，是 AE 补偿没生效。** Muse 给 60fps 直出补了 +330 个 AE 单位（= +1.0 EV），X8U 上这段一直没跑起来：`exposureCompensationUnits()` 用 `"video_size_4kuhd".equals(videoSize(mode))` 当门槛，而 7.006.352 的 pro video 模式 `h7()` 返回**空串**，门槛永远不通过。实测对照：直出关 ISO 3493 / 平均亮度 109，直出开 ISO 1770 / 平均亮度 63，正好一档。改成"尺寸未知不否决"之后，日志出现 `AE exposure compensation fix fps=60 direct=2 ... fix=330`，同机位成片平均亮度回到 120.8（离线用同一颗 cube 单次映射的期望值是 103）。补偿量可用 `persist.omnicam.loglut.evfix60` 微调，33 = 0.1 EV。

顺带：`KEY_CONFIGURE_LOG_VIDEO_MODE` 这条 HAL 会话参数在直出关时发的是 `mode=0`（原厂就算过），把 `KEY_CONFIGURE_MASTER_VIDEO_CUSTOM_LUT_NAME` 里的 LUT 名一起清空也不影响结果——说明 HAL 这两条参数不是上面那个 65 的来源，真正在合 LUT 的是 App 侧渲染器。

### 视频页 BasicTone 环境：缺的四个 HLG/HDR 表

X8U 的 `/odm/etc/camera/filters_lut` 有 157 个 cube，但没有这四个 light 表：

```
bt709_srgb_to_p3_srgb_3dlut_light.cube        bt709_srgb_to_bt2020_hlg_3dlut_light.cube
p3_srgb_to_bt2020_hlg_3dlut_light.cube        bt2020_hlg_to_p3_srgb_3dlut_light.cube
```

相机按名字要它们，读失败就带着缺失继续跑。Muse 在 X8U 上靠合并这四个文件让视频页环境起来（`payload/filters_lut`，取自 X9U 17.0.0.106 的 odm，同为 17³ ASCII `.cube`）。**Opus 第一版移植漏了这段绑定**，已在 `post-fs-data.sh` 补上，两个 profile 都 `bind_merged_dir`：X8U 原厂 157 条不动，只加这四个。

绑定后实测 `/odm/etc/camera/filters_lut` 从 157 变 **161**，`bind.log` 记 `live_count=157 merged_count=161`；LUT 面板能列出并加载自定义 cube（日志 `LUT callback preview loaded index=4 size=17 floats=14739`）。

X8U 上跳过的钩子在 `ModuleEntry` 里按 `DeviceProfile.isPkj110()` 判断，`Log.i("ModuleEntry", "device profile …")` 会打一行说明当前 profile。

### AI 灵感构图：入口被三道门挡着，引擎是缺的

功能本体在 X8U 的相机里是完整的——`com.oplus.camera.feature.aicomposition` 整包（取景引导、灵感卡片、图片选择器、提示气泡）、构图处理器 `xb.t`、状态机都在。缺两样：**授权表里的那一行**，和**真正算答案的类**。

**三道门**（`AiComposition.installGates`，全部指向同一张 protobuf 特性表）：

| 位置 | 方法 | 不加会怎样 |
|---|---|---|
| `com.oplus.ocs.camera.config.FeatureConfigureAdapter` | `getFeatureInfoList(int)` | 该 opmode 的特性名集合里没有 `com.oplus.camera.feature.ai_composition`，构图模块根本不实例化，快门左侧的入口图标不出现 |
| 同上 | `hasConfigFeature(String)` | `…aicomposition.realscene.support` / `…inspiration.support` 答 false |
| `com.oplus.camera.configure.CameraConfig` | `d(String, boolean, boolean)` | 同一对键。**极性有意义**：realscene 为 true 走"取景框打框 + 目标点"，false 会切到"灵感推荐"（上传静帧、等云端参考图），后者在 X8U 上返回 3111 并在界面上报"未识别到人像" |

顺带一个坑：入口打开后进照片模式，相机**自己**就开始构图（顶部"请转动手机，对准目标点"，离得太近会提示"距离太近，移远一点再构图"），不需要点任何按钮。模块设置里的「AI 灵感构图」开关是总闸，关掉即恢复原样。

**引擎**：`OplusAICompositionHelper` 的构造函数里 `new com.oplus.camera.aicomposition.OplusAIComposition()`，而这个类在 7.006.352 的 35 个 dex 里一个 class_def 都没有（`CompositionStateMachine` 同样没有）。构图处理器 `xb.t.f` 建 helper 时**没有 try/catch**，异常直接往上抛，构图线程就此断掉。所以 `installEngineBypass` 把构造失败吞掉、把 `initComposition` / `initTracker` / `setDumpEnabled` / `setUseGyro` / `release` / `runComposition` 全部短路，只留 `runCompositionStreaming` 这一条路给云端；它自己的方法体会在空引擎上抛错，`installStreaming` 的 after 里清掉异常后接管。

**实测**（2026-11-28，11:04，PKJ110 / 7.006.352）：

```
AiComposition: composition gates installed
AiComposition: composition feature added (opmode 1)
AiComposition: gate opened CameraConfig.d com.oplus.feature.aicomposition.realscene.support
AiComposition: cloud channel ready
AiComposition: cloud request 0 took 3711 ms
AiComposition: cloud 0: {"code":0,"data":{"zoom":2.3,"center":[384,409],…}}
AiComposition: cloud 1: {"code":0,"data":{"zoom":2.8,"center":[384,399],…}}
AiComposition: suggestion delivered {"outputNum":2,"crops":[…]}
```

取景器上出现白色建议框（框住红牛罐上部），倍率按建议推到 2.3× / 2.8×。云端一轮两个请求各约 3.7 秒，按 IoU ≥ 0.75 合并成最多两个框。

**注意**：`cloud_ai_shot_suggestions` 会把取景帧上传，所以这个开关默认关；打开前先确认愿意让画面出网。

### 入口的竖列：POP 模式的右栏比标准列靠里 52 px

`ai_composition_switch_button` 是按绝对位置挂在 `camera` 那层 `ScreenRelativeLayout` 上的，标准列（大师、照片）的右入口正好也在同一个位置，两者天然对齐。POP 模式不一样：它的两颗侧边按钮由效果容器自己摆位，柔光入口被平移成 884–980，入口却留在 936–1032，于是比脚下那颗图标贴边 52 px。

`CompositionEntryColumn` 不写死这个 52：每帧量一次「离入口最近的那颗可见右栏按钮」的中心，把自己平移过去，换机型、换 DPI 都跟得上。只在双方都不动的时候动手——列正在动（面板滑出）或入口自己被动过（显隐动画）就跳一帧重新对准，两套动画不打架。

实测（14:01，PKJ110 / 7.006.352）：POP 下 `moved -52 px onto the column`，入口 [884,1296]-[980,1392] 与柔光 [884,1458]-[980,1554] 同列；照片、大师两挡重算后 delta 为 0，位置不动。

### 哈苏超清：有焦段，没有焦段盘，构图得自己点焦段

照片、人像这些模式下，构图建议里的 zoom（云端给 2.2–3.0）能被相机自己落到预览上。哈苏超清不行：它没有焦段盘，只有 `0.6 / 1 / 3 / 6` 四挡（`ZoomSeekBar: clickValues: [0.6, 1.0, 3.0, 6.0], zoomPointMap: {ULTRA_WIDE=0.6, WIDE=1.0, DUAL=3.0, TELE=6.0}`），2.5 不是它的焦段。

**现象**：`AICompositionPresenter: executeZoom, currentZoom: 1.0, targetZoom: 2.5` 之后就没了下文——照片模式同样的日志后面会跟一条 `tryDumpZoomReachedPreview, currentZoom: 2.5`，哈苏超清永远等不到；倍率条还是 1×，但构图框和提示正常显示，两者对不上。

**为什么不靠「试一下看有没有生效」**：试过三个信号，都不可信。

| 信号 | 实测 |
|---|---|
| `ZoomSeekBar.getCurrentZoom()` | 构图变焦**不更新它**。照片模式画面已经到 2.5×，它仍返回 1.0，据此判「没动」会把照片模式的 2.5 误降成 3.0 |
| `lo.a.E5(float, boolean)` | 是 zoom 下发出口，哈苏超清传 2.5 时**照样被调用**，但镜头没动，所以「被调用」不等于「生效」 |
| `ZoomPresenter.commit(float, boolean)` | 哈苏超清下调用只刷新倍率点（`initZoomPointMap` 重跑一遍），预览不动 |

手动点 3× 是有效的，而且走的就是 `ZoomUIManager.onZoomClick`（`o2.Y(FZ)Z`，实测参数 `(3.0, true)`）。所以 `CompositionZoom` 只对 `highPixel` 生效：建议先 snap 到最近焦段（跳过 <1 的 0.6 档），crop 也按这个焦段算，再调 `onZoomClick` 下发——和用户点焦段完全同一条路径。

代价是变焦本身被相机判成「画面变化较大」，当前这轮构图直接结束（手动点也一样）。所以 `click` 成功后 1.6 秒自动点一次入口，在新焦段上重进一轮；这一轮建议本来就等于在用焦段，不会再动镜头，构图就稳住了。

实测（15:14，PKJ110 / 7.006.352）：`no zoom ring here, suggestions go to the focal lengths [0.6, 1.0, 3.0, 6.0]` → `suggestion delivered {"zoom":3,…}` → `focal length 3.0 tapped, taken: true` → `round ended by the zoom, entering composition again` → 第二轮 `{"zoom":3,"srcCrop":[501,115,757,457]}`（crop 已按 3× 画面算），界面 `Zoom: 3.00`、3× 高亮、提示与追踪圈都在。

云端建议封顶 3.0，正好落在哈苏超清的 3× 档，不会出现「建议 5.0 而它只有 6」的错位映射。其它模式一律不介入——它们本来就能自己变焦，多下一次请求反而是第二次互相打架的变焦。

### 拍照 ISZ 只能用「逐帧标签」这一层，会话参数会让每次快门崩掉

Muse 的 `PhotoIzoom` 有两条通道：把 `enableIzoom` 等厂商标签写进每一个静态请求（request 层），以及把 `EnableInsensorZoom` / `EnableSnapshotOnlyInsensorZoom` 写进**会话参数**（session 层）。X9 Ultra 上两条都开，PKJ110 上 session 层是致命的。

**现象**：按下快门约 1 秒后相机进程 SIGSEGV，照片一张都不落盘；连拍就是连崩。墓碑每次同一个签名：

```
signal 11 (SIGSEGV), code 2 (SEGV_ACCERR), fault addr 0x00000071b60103ef (read)
#00 …/libJniMetaTransform.so (find_camera_metadata_entry+72)
#01 …/libJniMetaTransform.so (Java_…_ApsTotalResult_getMetaValue+60)
#06 …com.oplus.camera.unit.sdk.jar (ApsTotalResult$CaptureResultWrapper.get+180)
#08 …com.oplus.camera.unit.sdk.jar (ApsCaptureResult.<init>+98)
#10 …com.oplus.camera.unit.sdk.jar (ApsProcessor.addPictureMeta+68)
#12 …com.oplus.camera.unit.sdk.jar (ConsumerImpl.lambda$metaBufferProcess$32)
```

线程 `CaptureImageThr`，`ConsumerImpl` 的拍照元数据回调里，拿到的 `TotalResult` 指针是坏的。

**定位**（2026-11-28，全部只用 setprop 二分，不重编）：

| 条件 | 结果 |
|---|---|
| 全开（session + request） | 崩 |
| `persist.omnicam.photoisz.tags=-`（两通道都停） | 存片正常 |
| `persist.omnicam.photoisz.layer=request`（只留逐帧标签） | 存片正常 |
| `persist.omnicam.photoisz.layer=session`（只留会话参数） | **崩** |
| 会话参数换成四摄数组 `array=0,1,0,0` | 仍崩 |

所以不是取值形状的问题，是**会话参数本身**：HAL 拿到 `EnableInsensorZoom` 后把 snapshot 切到裁切读出（`OemLayer::FeatureRDISnap` 那条路），回给应用的 total result 元数据应用自己读不了。顺带解释了同一天更早的两次崩溃——09:43 的 `FeatureRDISnap::CopyRDIBufferToHAL`（HAL 侧）和 09:54 的 `libAlgoProcess app_cmd_addFrameBuff`（同一个 RDI 拍摄路径）。

**改法**：`PhotoIzoom.layer()` 在 PKJ110 上默认 `request`，其余机型仍 `both`；显式 `setprop persist.omnicam.photoisz.layer both` 可以把 session 层打开做实验。逐帧标签本身不会触发这条路径，1× 下 HAL 自己的 `IsIZoomRequireForCamera` 会按变焦比否决，所以留在默认开。




## GR 的设置读取器：按构建选偏移

`android::getSettingInt` 没有导出，GR 靠它读 `gr_effect_size` 判断这一帧是不是理光（63）。原先写成 `dli_fbase + 0x15389cc`——那是 7.006.103 的 `libAlgoInterface.so` 里的位置，换一台机器就指到别的函数上。

现在 `gr_basictone.cpp` 里是一张布局表，每项带**偏移 + 函数前四条指令**，逐项比对；表里已有 PMA110 7.006.103/7.006.77 与 PKJ110 7.006.94/7.006.317。比对前先用 `dl_iterate_phdr` 确认该地址落在共享对象已映射的段内（否则另一个构建的偏移可能落在段间空隙，读一下就崩）。一个都没命中时把访问器留成空，`isGrFrame()` 答“不是理光”，成片走原厂影调——只丢 GR 的 LMT 树，不崩相机。

新机型/新固件要加一项：从它的 `libAlgoInterface.so` 按段映射取出该地址的前 16 字节，连同偏移记进 `kSettingIntLayouts`。

## 符号指纹在 X8U 上的差异

`assets/symbols.json` 是按 X9U 相机 7.006.103 抓的指纹，X8U 的相机 7.006.x 有两处代码结构和它不同。首版在 X8U 上解析出 9 条失败，其中 5 条计入诊断页：

| 符号 | 原因 | 处理 |
|---|---|---|
| `FilterPresenter.styleCurrent` | `2 matches`：`i3()` 和 `l3()` 都调用 `currentIndex()` 与 `DataManager.getOr()` | 加 `notInvokes: FilterGroup.getTypeList` 排除 `i3()`，唯一落到 `l3()` |
| `FilterPresenter.styleFilter` | 依赖上一条 | 随上一条自动恢复 |
| `SoundPlayer.unsilence` / `.ringerWait` / `.silence` | X8U 把「等铃声模式就绪」**内联进** `unsilence`，没有独立的 `ringerWait()` | 新增 `SoundPlayer.unsilenceInlined` / `.silenceInlined`，用是否直接调 `ConditionVariable.block` 区分；`ShutterSound` 按 `DeviceProfile.isPkj110()` 选 |
| `Card.custom` | X8U 把 `Shutter.keyEvent` 那句日志抽成了独立类 `Lmp/u`，`Shutter.keyEvent` 唯一命中那个 lambda，于是「被 layout 写、被按键读」的字段集合为空 | 标 `optional`（见下） |

`i3()` 为什么不是 `styleCurrent`：它含 `"sticker"` / `"common"` 且调 `FilterGroup.getTypeList`，已被 `FilterPresenter.groupIndex` 唯一匹配；语义也是「按组名的组内位置」。`l3()` 读 `Lp9/f.a1`，在 X8U 上是 `key_master_mode_current_preset_index`，正好对上 `LegacyFilterPanel` 在 `openMaster` 时 `masterPages.pageOf(cameraIndex)` 的用法。

剩下 7 条标 `optional`，它们在 X8U 上**本来就不需要**：

- `PresetPopup.items` / `.listener`：大师预设菜单在 X8U 上走 `CameraPopup.show/refresh/dismiss` 分支，那三条都解析成功。
- `SoundPlayer.silence` / `.unsilence` / `.ringerWait`：老结构，X8U 用 `*Inlined` 那一对。
- `CameraManager.handler`：只是 `silence()` 缺失时的后备。
- `Card.custom`：唯一真降级的一项——`FilterCards` 的大师卡片标签因此不装，其余不受影响。X8U 上 `Card.layout` 写 `p` / `o` 两个 boolean，但找不到稳定的「按键读取方」，猜字段会写坏 UI 状态，所以宁可不做。

日志现在分两栏：`N missing`（真失配，诊断页取这个数）与 `M optional`；明细行用 `  MISSING ` / `  optional ` 前缀区分，`grep '  MISSING '` 就能定位真问题。修好后的实测结果是 `490 resolved, 0 missing, 7 optional`。

## 与 Muse 的差异（为什么不是整包照搬）

两台机器的功能集不同：Opus 有 OpenGate、移轴、MONOPAN 50、大师 LUT 槽、快捷 EV 尺、AI 构图，Muse 没有；Muse 的鱼眼、流光胶片、成片颗粒补丁按 `libmsnativefilter.so` 的具体字节改，Opus 用另一套（`tools/patch_msnativefilter.py`）改同一个库。所以**只搬与设备有关的层**：设备识别、X8U 的配置/库 payload、按库指纹选补丁、决策树重定向、原厂后端策略。Opus 自己的 X9U 专属实现留在原处，在 X8U 上要么不加载，要么缺符号自动跳过。

## 上机验证清单

1. 刷入后看 `/data/adb/modules/ricoh_pop_x9u/bind.log` 第一行 `begin profile=`、`/data/adb/modules/ricoh_pop_x9u/mount.log` 的 `begin profile=`：两者都应是 `PKJ110`。
2. `bind.log` 里应出现 `pkj camera stock md5=…` 与 `payload=…/payload_pkj110`（或 `_201`）；没有 `FAIL`。
3. `mount.log` 里 X8U 三个库的字节数应是 `538400 / 60867488 / 7992584`，且 `detached stale bind` 只在升级后第一次出现。
4. 打开相机，LSPosed 日志里应是 `Symbols: camera: 490 resolved, 0 missing, 7 optional`；`grep '  MISSING '` 应为空（只有 `  optional ` 行）。数字对不上时先删掉 `com.oplus.camera/files/cache/jiege_symbols_camera.json` 再开相机，避免读到旧缓存。
5. 设置页主页状态卡应为绿色；灰/红时导出日志。
6. 逐项过：GR 拍摄 → POP 拍摄（看 `PopPort` 的 `decision remap` 日志）→ 相册调色盘 → 大师色彩选一个 look 拍一张 → 25MP 开关 → 6X 预览（竖条纹是否消失）。
7. 调色盘成片：长按/点开右侧菜单那个"正方形虚线十字"入口，拖影调或饱和度，拍一张，相册里应与预览一致。不一致先看 `logcat | grep iPaletteFlag`：成片那趟是 1 就说明后端对了，是 0 就是 X10 后端没绑上（`apply-now.sh --check` 会报）。

## 哈苏超清的滤镜：presenter 是配置+工厂两道门

哈苏超清（`high_pixel_mode`）原厂没有滤镜，不是因为缺入口，而是因为链条上有两道独立的门，缺一道就什么都不出：

1. **feature 图里没有 filter**。`camera_unit_feature_config.protobuf` 中 `high_pixel_mode` 的五个 unit
   （`common` / `rear_main` / `rear_wide` / `rear_tele` / `rear_ultra_tele`）只列了 15 / 3 / 2 / 2 / 2 个
   feature，`com.oplus.camera.feature.filter` 不在其中。补上之后，可以看到相机自己的
   `FeatureManager` 组的清单里出现了 filter（用 hook `createFeatures` 的入参确认）。
   补丁形状：照抄 `xpan_mode` 的 `common` 那一条 12 字节 entry
   （`08 61 10 6a 18 66 20 6b 28 04 30 2e`，即 name / `feature_filter_index` / `[0~100]` / 0 /
   `main_menu,…` / `int`），追加到上面五个 unit 的末尾。字符串池不动，只改 `high_pixel_mode` 这一段。

2. **工厂的模式白名单**。`FeatureFactory.d(cameraId, mode, feature)` 的答案来自编译进 app 的
   mode/feature 表，哈苏超清不在 filter 那一格里，所以即便 feature 进了清单，`FilterPresenter` 也
   不会被采纳。答案在 `hasselblad` 之外要单独放行这一对。

即使两道门都打开，`FilterPresenter` 也是在**模式已经进入之后**才被注册进 feature manager 的，
它自己的 `create(Bundle)` 没有跑过，`FilterPresenter.menus` 是空的 —— `FilterMenuHolder.menu()`
因此返回 null，入口点下去没有面板可显示。从人像切过来能用，用的是人像那个**已经 create 过**的
presenter（旧对象残留），跟哈苏超清自己的例子无关。

因此判断某个模式是否有滤镜能力，不能只看 `BaseMode.Hi()` 或 `getSupportFunction("pref_filter_menu")`
——那两个只决定按钮显不显示；能不能开面板取决于 `FilterPresenter.menus` 里有没有 menu。

## 哈苏超清：入口点开是「风格/柔光」而不是滤镜

现象：冷启动进哈苏超清，点右侧效果入口，弹出的是「风格」页（无 / 柔美 / 朦胧），不是 52 个滤镜；
同时日志里是 `NullPointerException: Attempt to invoke virtual method 'void eg.m.t(boolean)' on a null`。

反编译确认（`Lcg/v;` = FilterPresenter，`Leg/m;` = FilterMenuListener）：

- `FilterPresenter.showMenu(Z)`（`U4`）的顺序是
  `menu.setPaletteMode(a4())` → `menu.k6(modeName, z)` 显示菜单 → `F2()` → … →
  最后 `this.M.t(true)`。`M` 是 `Leg/m`（菜单监听器），只在 `create`（`N1`）里
  `new Leg/m(ui, ah/a, this); menu.setFilterEffectMenuListener(M)` 时建立。
- 哈苏超清的 presenter 由工厂建出来，但 `create` 在 `P`（`Leg/l` 菜单持有者）建好之后、
  `M` 赋值之前就中断了（相机侧被吞掉，日志无异常）。于是 `menus` 有值、`M` 为 null：
  面板能显示，但内容落在模式的「风格/柔光」列表上，且 `showMenu` 末尾那句 `M.t(true)` 必抛 NPE。
- 所以判断「presenter 是否可用」不能看 `menus` 是否为 null，要看 `Leg/m` 监听器有没有建出来。

修复方向（本轮已改）：入口点击时若监听器缺失，按签名反射调用 presenter 的生命周期分发
`Q(int what, Bundle, boolean)`，`what=30001` 即 create，让 presenter 自己把 `M` 建起来；
建不起来就直接返回，不再进 `showMenu` 撞 NPE。

## 右侧效果按钮是共用的，模式判定要看当前模式实例

`camera_menu_right_enter_button` 只有一个对象，切模式复用。用「presenter 的 modeName」判断
当前模式会失效（哈苏超清的 presenter 是相机最后留下的那个，切到别的模式它照样回答 highPixel），
于是专业视频也冒出了滤镜图标。改成：hook `BaseMode.Hi()`（任何模式都会问）记下最后一个来问的
模式实例，只有它是哈苏超清的模式类（`Lgm/a0;`）时才显示按钮、才接管点击。

## 哈苏超清滤镜（第三轮）：列表选源与 Presenter 归属

短按入口（`LegacyFilterPanel.openEntry`）原先复用了长按的整套路径，并且从「最近构造的 presenter」里取实例，
所以 1) 拿到的是上一个模式留下的 presenter，2) 弹出的列表来自柔光分支。

### 列表有两条分支（`FilterPresenter.T2()` = 短按重新灌条的那次调用）

`cg.v.T2()` 里按 presenter 自己的 `M0` 字段选源，两分支返回的都是 `ArrayList<FilterBean>`：

| 分支 | 调用 | 组 | 实际 mType（前几个） |
|---|---|---|---|
| 柔光 | `bg.c.q(cameraId, ctx, modeName, z)`（静态） | `sSoftLightFilterGroup` | `default`、`portrait.softlight.menglong`、`portrait.softlight.roumei`、`portrait.softlight.menghuan`（4 条） |
| 普通滤镜 | `bg.c.k(cameraId, ctx, mode, modeName, z)`（实例，presenter.R） | `sFilterGroup` | `default`、`qing_tou.bin`、`hu_po.bin`、`portra400_normal.bin`、`800t.bin`、`fuji_cc.bin`、`fuji-nc.bin`、`fuji-proNegHi.bin` …（52 条） |

M0 的语义由 `openSoftLight(Z)`（= `z4`）与 `O4()` 给出：柔光入口 `M0=0, N0=1`，滤镜 `M0=1, N0=0`。
哈苏超清的 presenter 是工厂建的，M0 保持 0，所以短按走了柔光分支。

处理：`hookListSource` 在**仅哈苏超清 + 功能开关打开 + 本次是我们打开的滤镜面板**时，
把 `bg.c.q` 的返回换成同参数的 `bg.c.k(...)`（mode 取 presenter 自己的 `ah.a`，与相机原生路径一致），
柔光入口本身不经过这里（`open` 为空），保持独立。

### Presenter 只接受本模式的实例

`openEntry(button, mode)` 现在要求 presenter 的 `ah.a` **就是**当前模式实例（`BaseMode` 实现了 `ah.a`，
`Lgm/a0` 继承它）：`of(presenters, activity)` 命中后要过这一步，`cameraPresenter(activity)` 同样；
原来「取最近构造的 presenter」的兜底已删除。共用按钮的自定义点击在 `lastMode` 不是哈苏超清时直接交给原厂监听。

### 交接：滤镜列表已显示，成片未测（2026-11-28 20:40 收尾）

**结论**：哈苏超清短按滤镜入口，现在能列出 52 条具名滤镜卡片（大师童话、大师风光等），能关闭、能重开；冷启直接进该模式也成立。修复由另一次会话（用户称「国际版 WorkBuddy」）完成，代码留在工作树里，**未提交**。用户 20:38 明确：这次「只做好了滤镜列表显示，成片没有测试」，所以对外只能说列表可用，不要说滤镜可用。

**本轮的修法**：已有 52 条正确的 `FilterBean`，但 `cg.v$a.imageReady(GLModelParam)` 读取 `cg.v.X`；`X=false` 就直接返回，不把现成的绘制模型送到横条 GL 队列。原厂在 `cg.v.k2(Z)` 置 `X=true`，而点击时补的 `Q(30001, …)` 只完成创建，不能代替进入阶段。补丁只在本机型、本相机版本、当前 `highPixel` 短按打开的 Presenter 所持有的原厂回调里，临时放行这个字段；回调退出恢复原值。不补跑整段生命周期，不修改其他模式。

**真机已确认**：`work/highpixel-image-ready.log:5369` 记录 `X=false`，`:7173` 记录正确模型到达横条渲染器、有纹理且无异常。`work/shots/highpixel-cold-first-tap.png` 显示冷启首点已有大师童话、大师风光等具名缩略图，`work/shots/highpixel-cold-reopened.png` 是关闭重开记录；`work/shots/highpixel-preview-amber.png` 显示琥珀成功高亮。与 `highpixel-preview-standard.png` 对照，取景画面有色值差异。签名测试 APK `work/highpixel-image-ready.apk` 已覆盖安装验证；未提交、未更新仓库根目录的 KSU ZIP。

**未关闭的问题**：成片还没测。本轮已有 8192×6144 测试照片落盘，但 `work/highpixel-live-evidence.log` 中的几次拍摄请求仍显示 `filterOpen=false, filter=default`，不能据此宣布成片套了滤镜。继续时先用同机位拍「标准 / 大师风光」对照，并核对 UI 的 type、预览实际参数和成片请求是否一致。若确认请求回到默认，优先查 `FilterPresenter.select/u4` 的 `M0` 普通滤镜分支是否写入 `bg.c.x`，以及 `p3/d3` 读回的滤镜类型；UI 的当前高亮和横条缩略图不代表成片选择已写入。选择读写一致后，再判断 APS 算法是否需要接续；不要先改 HAL/APS 或硬塞滤镜参数。焦段切换、开关关闭、多模式回归未完整覆盖。

### 为「哈苏超清滤镜」加过的全部改动（归档）

这一块功能是分四轮叠出来的，任何一条撤掉都会退回某一个已知故障。接手动代码前先看这张表，别把某一条当成"多余的兼容"删掉；也不要在它之上再叠一层新方案。

| # | 层 | 位置 | 作用 | 撤掉后的表现 |
|---|---|---|---|---|
| 1 | 配置 | `module/payload_pkj110/camera_unit_feature_config.protobuf`，`high_pixel_mode` 五个 unit 末尾各加一条 12 字节 filter entry（`08 61 10 6a 18 66 20 6b 28 04 30 2e`，照抄 `xpan_mode`） | 让相机认为该模式有 filter feature | feature 清单里没有 filter，整条链不启动 |
| 2 | 工厂 | `HighPixelEffects.hookPresenterGate`（`FeatureFactory.d`） | 对 `highPixel + filter` 这一对放行，其他 feature 仍用原厂表 | presenter 不构造，入口点开无面板 |
| 3 | 入口按钮 | `HighPixelEffects.hookEffectPanelEntry`（`BaseMode.Hi` 记当前模式实例）、`hookEntryVisibility`、共用按钮的点击分流 | 只在哈苏超清显示按钮；非该模式把点击交还原厂 | 按钮不显示；或专业视频冒滤镜图标、点开是柔光 |
| 4 | Presenter 生命周期 | `LegacyFilterPanel.ensureCreated`（反射 `Q(30001, Bundle, false)`）、`listenerOf` 判 `Leg/m` | 补跑 create，把 `FilterMenuListener` 建起来；建不起来就不进 `showMenu` | `menus` 有值但 `M` 为 null，`showMenu` 末尾 NPE，面板落到风格页 |
| 5 | 列表选源 | `LegacyFilterPanel.hookListSource` | 仅哈苏超清 + 开关开 + 本面板打开时，把 `bg.c.q` 换成同参 `bg.c.k` | 出 4 条 `portrait.softlight.*`（无/柔美/朦胧） |
| 6 | Presenter 归属 | `LegacyFilterPanel.openEntry(button, mode)` 要求 `modeOf(presenter) == 当前 mode` 同一实例，已删「最近构造」兜底 | 禁止借用别的模式残留的 presenter | 冷启无反应，只有「人像→哈苏超清」能用 |
| 7 | 页面接管 | `LegacyFilterPanel.hookSoftLightPage` + `paletteList=false` / `softLightMenu=false` | 面板打开期间把 `setIsSoftLight` / `setPaletteMode` 压成 false | 弹出的是柔光档位，不是滤镜 |
| 8 | 帧推入 | `LegacyFilterPanel.hookHighPixelImageReady` | 只在本次短按打开的 presenter 的原厂回调里，`imageReady` 前把 `cg.v.X` 临时置真、退出还原 | 52 条数据正确，但横条空白（模型不进 GL 队列） |
| 9 | 展开/收起 | `ExpandedFilterMenu.expand/collapse` 接入 `openEntry` | 接管无美颜菜单时的展开与「点预览收起」 | 面板能开不能收，控件不隐藏 |
| 10 | 观测 | `HighPixelDiagnostics`、`LegacyFilterPanel` 里各处 `answered` 日志 | 记录门、列表来源、模型、成片请求 | 只影响排障，不影响功能 |

第 1–3 条是第一、二轮（配置 + 工厂 + 按钮），第 4–7 条是第二轮末到第三轮（生命周期 + 选源 + 归属 + 页面），第 8–9 条是本次（帧推入 + 展开收起）。第 8 条是这次真正把空白滤条修好的那一条，也是唯一必须跟着相机版本走的一条：它按 `PKJ110` + 相机 `7.006.352` + `cg.v` 内部字段形状（`X`、`H1`、`cg.v$a.a`）逐项校验，形状不对就整段不装，不会写坏别的构建。

**接手限制**：已按用户要求停止测试。重新开始前保留未提交改动与现有证据；测试机是临时 root，**不要硬重启或重启系统**。需要重载时只重启相机进程。`work/` 在 Git 忽略范围，不要指望从仓库历史找回其中的 APK、截图和日志。

## 哈苏超清滤镜（第五轮）：改用照片模式的卡片行，不再打开原厂面板

**为什么改**：第三、四轮修好的原厂横条虽然能出 52 条卡片，但它是**风格/柔光那套容器**（标题是「风格」、点预览会收起、没有滑动手势），而且横条的 GL 表面要等几帧才建纹理，冷启第一次点开是空的、要再点一次（`strip draw window` 之前没有任何模型到达）。用户判断「是柔光的框架装进了滤镜」，并要求改用 Muse 版那种照片模式的显示方式。

**做法**（照搬 `E:\OmniCam-Muse-main`，该工程**已适配相机 7.006.352**，不是 7.006.317，类名与资源可直接对照）：

- 新文件 `app/src/main/java/local/jiege/hook/filterpanel/HighPixelFilterRow.java`：**不打开原厂面板**，在 activity 的 decor 上自绘照片模式那一行——一张固定卡片（上半黑条白字=滤镜名，下半白条=类别）+ 五个圆点；预览卡片**上半部**左右滑切换（第六轮改成整块预览都能滑，见下一节），点取景画面或再点入口收起。卡片位置取自入口按钮的上沿（`camera_menu_right_enter_button.top - 行高 - 10dp`），不覆盖入口，所以入口还能当开关。
- 列表用 presenter 自己的 `FilterPresenter.types`（= `bg.c.o(mode, modeName, z)`，本模式落到 `sFilterGroup`，52 条）；选中走 `FilterPresenter.select(index)` + `apply(index, softLightIndex, styleIndex, groupIndex)` + `FeaturePresenter.resetState`，与原厂横条点一下的调用完全一致，不加任何队列/后处理。**不用** `applyFilter`（会二次进入原厂横条处理，第二次把 look 丢掉，Muse 也踩过）。
- `LegacyFilterPanel.readyPresenter(activity, mode)`（新增，包内可见）：复用既有的「presenter 必须属于当前模式实例」匹配 + `ensureCreated` 补 create。
- `HighPixelEffects.tapFallback`：先试行窗口，失败才回退原厂面板；`showEntry` 在「当前不是哈苏超清」或开关关闭时调 `HighPixelFilterRow.hide()`（行挂在 decor 上，不自己收就会跟到别的模式）。

**期间修掉的两个真机问题**：

1. **切走再切回没反应**（用户报）：相机每次进模式都会重设入口按钮的 `OnClickListener`，把模块的点击顶掉，而模块只在 `clickable` 里记一次按钮、不再重绑。改为在 `View.setOnClickListener` 的 after 钩子里，凡是相机绑了非模块的监听，就 `view.post(showEntry)` 重新绑回（`clickable.remove` 后再 `add`）。日志 `entry tap: module tap bound`。
2. **关闭再打开显示第一个滤镜**：presenter 的 `currentIndex` 在本模式不跟随我们选的值，改成模块自己按 presenter 记住 `current`（`driven`）。

**实机（PKJ110 / 7.006.352）**：冷启首点即出「标准」（不再需要点两次）；上半部左滑两次到「清透」→「琥珀」，预览色值确实变化（同一区域 原图 R125/G89/B60 → 清透 136/101/74 → 琥珀 150/106/68）；点画面收起、再点入口收起、切人像/理光/专业视频/XPAN 行都会收起，切回哈苏超清再点能打开。

**已知缺口**：

- **调色盘暂无入口**。原厂面板里那张调色盘卡片随面板一起去掉了；要恢复得单独接（Muse 是 `MasterPalette` + `HighPixelPaletteRoute` + `PaletteCaptureExport` 一整套）。别为了它把原厂面板重新接回短按。
- **成片仍未测**。预览已确认套上滤镜，拍摄请求是否带 `mbFilterOpen/mFilterType` 没验；Muse 那边是靠 `HighPixelFilters.hookCaptureTag` 往请求里写这两个字段，Opus 还没搬这段。要验就按第四轮那条走：同机位「标准 / 琥珀」对照，看请求里的 filter 字段。
- 名字来源：`sFilterGroup` 把 none 叫「原图」，照片模式卡片印「标准」，行里按 `camera_filter_none → effect_style_standard` 改名（与 `LegacyFilterPanel.cardNames` 同一规则）。


## 哈苏超清滤镜（第六轮）：划几次之后变成切模式

**症状**：第五轮的行窗口能开、能滑，但连着滑三五次后，再滑就变成**切换相机模式**（日志 `Watermark: DBG switch highPixel->portrait`），行窗口随之收起；冷启第一次点开的行窗口还出现过「日志说建好了、屏幕上却没有卡片」。

**两个根因**：

1. **滑动区域只有预览的上一半**。第五轮把触摸层做成 `frame_layout.top .. top + height/2`（本机 330–1050），而原厂「在取景画面左右拖 = 切模式」的手势监听的是一整块预览（330–1770）。手指稍往下（1100 以下）就漏过去，被相机当成切模式。日志上表现为 `selected` 连续几条之后突然 `DBG switch`。
2. **Presenter 首次 create 会把我们的视图压到下面**。冷启第一次点入口时 `readyPresenter` 会补跑 `Q(30001, Bundle, false)`，这次 create 重建了模式的控制器，相机自己的视图被抬到 decor 顶层，行窗口与触摸层被压在下面——于是「日志有、画面没有、点击全给相机」。

**改法**（`HighPixelFilterRow`）：

- **触摸改从 `Activity.dispatchTouchEvent` 拦**（`HighPixelFilterRow.install()`，由 `HighPixelEffects.installCamera` 调一次）：行窗口打开时，`ACTION_DOWN` 落在取景区内就把整串事件接管（`setResult(true)`），UP 时按位移判滑动/点击。这样不再依赖视图层级，相机之后抬多少视图都盖不掉。多指（缩放）不拦。
- **取景区按用户要求取整块预览**（`frame_layout` 全高，本机 330–1770），不再分上下半：只要在取景画面上划就切滤镜，和照片模式一致。快门（1839–2037）、入口按钮之外的底部模式栏（2121–）不在取景区内，仍归相机；入口按钮虽然落在取景区里，点它同样是「收起行窗口」，行为不变。
- 视图层级仍保留兜底：`raiseLater(...250ms)` 与 `raiseLater(...900ms)` 在 create 重建之后再 `bringChildToFront` 一次，修掉「日志说建好但看不见」。
- 顶部控件（闪光灯、JPG、设置，y≈180–240）在 `frame_layout` 之上，不受拦截，行窗口打开时仍可点。

**实机（PKJ110 / 7.006.352）**：

- 冷启首点 0.7s 后卡片「标准/原生质感」可见，3s 后仍在（不再出现建好却看不见）。
- 连续 12 次滑动，y 分别取 600 / 700 / 800 / 900 / 1000 / 1100 / 1250 / 1400 / 1450 / 1550 / 1650 / 1750，全部切滤镜（`selected` 12 条），期间**没有** `DBG switch`。
- 原来必炸的区域 y≈1600（行窗口下方、快门上方）现在也能切；y=1750（取景区最下沿）同样可以。
- 切理光 GR 再切回哈苏超清，点入口能开、能滑；关闭行窗口后滑模式栏仍正常切模式。

**副作用（可接受，写清楚免得被当 bug）**：行窗口打开期间，取景区内的点击一律变成「收起」（包括右侧景深/人像圆钮、变焦数字），这是接管整块取景区的必然代价；关掉行窗口就恢复。若以后要保留变焦点击，得改成「横向位移超过阈值才接管」，但那样相机自己也会先收到前几帧、可能同时切模式，不划算。

## 哈苏超清滤镜（第七轮）：成片不带滤镜颜色

**症状**：卡片行能选、预览即时变色，但拍出来的 8192×6144 是标准色。

**根因**：卡片行只驱动 `FilterPresenter`，那是**预览**通道。照片模式横条除了驱动 presenter，还在构建拍摄请求时往请求 tag 上填 `mbFilterOpen` / `mFilterType`，SDK 的滤镜段是照那里选的。哈苏超清原本没有滤镜特性，没人填这两个字段，请求一路是 `filterOpen=false, filter=default`，所以取景有颜色、成片没有。

**改法**：新增 `app/src/main/java/local/jiege/hook/highpixel/HighPixelCaptureFilter.java`（照 Muse 的 `hookCaptureTag`，只留模式限定的部分）：

1. **构建请求时写字段**。`ApsProcessor` 里所有首参是 `CameraRequestTag` 的方法都 hook（本次 35 个），before 时把选中的 type 写进 `mbFilterOpen=true` / `mFilterType=type`，并同步写 `mApsRequestTag` 上的同名字段——算法段是从 APS 那个 tag 选的。只 hook `createMetaItemInfo` 不够：算法列表在它之前就被读走了。
2. **把滤镜段加进算法列表**。`createMetaItemInfo` 的 after 里，如果列表还没有 `aps_algo_filter` 就追加。哈苏超清自己的列表是 `[aps_algo_hybridraw, aps_algo_rotate_mirror, aps_algo_upscale, aps_algo_hdr_transform]`，没有滤镜段；只填字段不选段，成片照样是原色。

**生效范围**：只有 `mCaptureMode == high_pixel_mode`、`HIGH_PIXEL_EFFECTS` 开关打开、且当前不是 `default` 时才写。其余模式、以及哈苏超清下选「标准」，请求与原厂逐字节相同。

**类型从哪来**：`HighPixelFilterRow.currentType()`。行窗口原来只存 `types` + 索引，关掉时把列表清空了，成片侧拿不到名字，所以单独加了 `selected`（type 字符串），`hide()` 不清——关掉行窗口后预览仍带着滤镜，此时拍照必须还能拿到。`show()` 也改成优先按 `selected` 找回索引。

**过滤无成片 ID 的滤镜**：照 Muse 的做法查 `FilterHelper.sFilterPathConvertMap`，没有 ID 的滤镜只留预览（硬发会让请求失败或出坏图）。查表失败时保守放行，不静默丢滤镜。

**实机验证（PKJ110 / 7.006.352）**：

- 请求日志 `HighPixelRequest`：`palette=false filterOpen=true filter=hu_po.bin algorithms=[aps_algo_hybridraw, aps_algo_filter, aps_algo_rotate_mirror, aps_algo_upscale, aps_algo_hdr_transform]`——字段和滤镜段都在了；不选滤镜时列表里没有 `aps_algo_filter`，与原厂一致。
- 成片颜色（同机位、同画面）：基线 R98.5/G94.2/B81.2 → 琥珀 R103.9/G97.6/B80.3（偏暖）→ fuji-nc 平均饱和度 60.5→54.8（褪色）；**blackandwhite_HC 那一张 R=G=B=88.2、平均饱和度 0.0，是纯黑白**，说明滤镜真的进了成片管线，而不只是改了个字段。
- 分辨率仍是 8192×6144，加滤镜段没有掉 50MP 放大。用户实机确认「成片已经带滤镜颜色了」。

**未覆盖 / 待观察**：

- 有一类请求（当时是 `800t.bin`）出现 `palette=true`、`softLight=true/2`，算法列表里**没有** `aps_algo_filter`——这类走的是调色盘/meicam 管线，算法列表被那条管线自己改写，成片是否套滤镜**没有单独验证**。如果以后有人反馈「个别滤镜成片不带色」，先按这条查：palette 管线的请求要不要也补 `aps_algo_filter`（Muse 在 palette 路径上是靠 `HighPixelPaletteRoute` 送 identity LUT 解决的，那套 Opus 还没搬）。
- 成片的分辨率、HDR/UltraHDR、连拍、关开关后的回归只做了抽查，没有逐项跑完。

## 快门内存门禁：它到底判什么，以及为什么只放行内存

**这道门禁的本体**（PKJ110 / 7.006.352，`MemoryGateClass` 解析到 `in.d`）：

- `in.d.m(Activity, long): boolean`，唯一调用方是 `com.oplus.camera.module.BaseMode.Td(ZZZZ)Z`，也就是 **`isReadyToCapture`**。另一处 `gm.u0.l2()Z` 直接转发同一个结果。
- 返回 false 时 `Td` 会：打 `isReadyToCapture, memory or storage is not enough`、弹提示、`DcsReporter.separateReminder(..., "memory_capture", ...)`、上报 `CF_MEMORY_OR_STORAGE_IS_NOT_ENOUGH`（`T1=5`），然后 `return false` —— 这就是用户看到的「快门按不动」。

**它内部只判内存，三段**（dexdump 逐条读出来的）：

| 段 | 内容 | 是否影响返回 |
|---|---|---|
| 1 | `runtime.totalMemory - freeMemory`（已用堆）与 `minLeftMemory` 比；而 `minLeftMemory` 在构造函数里被置成 `Runtime.maxMemory()` | **是** |
| 2 | `ActivityManager.MemoryInfo`：`availMem > threshold && !lowMemory` | **是** |
| 3 | 存储：`mUsedStorage < mLeftStorage`（`in.f.c` = 可用存储−50MB，`in.f.d` = 本次已用） | **否，只打日志** |

第 3 段读完后直接 `return v11`，`v11` 只被第 1、2 段写过。所以「存储不足」从来不是关掉这道门的理由 —— 界面上的文案是 `memory or storage`，但代码里只有内存。

**改法**（`hook/capture/MemoryGate.java`）：

1. 不再 `hookAllMethods("m")` 无差别接管。只钩**返回 boolean** 的那一个（本次解析到 `m(Activity, long): boolean`，只剩 1 个），同类里其它同名方法一律不动 —— 对它们 `setResult(Boolean.TRUE)` 轻则无效，重则在快门路径里抛异常。
2. 放行条件从「无脑答 true」改成「**确实是内存原因才答 true**」：`after` 里 stock=false 时，用与字节码完全相同的两个比较复算一遍（堆 `used >= maxMemory`；`lowMemory || availMem <= threshold`）。命中就放行，没命中就保留原厂的拒绝。这样「存储（或以后版本新增的其它否决）仍按原厂」是**由代码保证**的，不是靠「反正现在没有存储判定」。
3. 装的时候把命中的签名写进日志（`hooked m(android.app.Activity, long): boolean`），前 5 次调用带读数与调用链（`readings` / `from`）。原来只有 `opened` 一种日志，内存够时什么都不打，「没触发」和「没钩上」分不开 —— 这也是之前误以为它没工作的原因。

**开关**：`persist.omnicam.memgate=0` 回原厂；`=1`（默认）按上面放行；`=2` 只观察不改（`watch only`）。

**实机（PKJ110 / 7.006.352）**：

```
MemGate: hooked m(android.app.Activity, long): boolean
MemGate: installed on 1 method(s) of in.d
MemGate: called m(...) -> true | heap 50745560/536870912, avail 1678450688,
         threshold 679477248, low false | memory short=false | from ... BaseMode.Td
```

`threshold = 679477248` = **648 MB**，正是这个问题一开始的由来。原厂这次答 true，复算 `short=false`，两者一致 —— 说明复刻的比较与字节码对得上。avail 掉到 648 MB 以下时，原厂答 false、复算 `short=true`，快门就会被放行。

**没做到的**：没有实机把 avail 压到 648 MB 以下去跑 false 分支（需要把机器内存吃满，风险不值当），所以「放行」这一侧是字节码对照 + 读数一致推出来的，不是实测。要实测的话，`=2` 观察模式下开一堆占内存的应用即可看到 stock=false 的那一行。

**旁注**：`in.f` 的存储字段 `c`/`d`/`e` 全仓只有 `in.f.a(J)`（更新统计）和 `in.d.m`（打日志）在用，没有任何 UI 或 capture 路径拿它否决快门。

## GR 参数盘：GR 只有预设、调不了参数

> **更正（2026-11-29 实机复核）**：这条当时是照 Muse 的清单记的缺口，实机上不成立 —— 原厂 GR 页
> 本来就有参数面板，只是入口藏在「风格条最左侧的小图标（`gr_edit`）」后面，而且参数条刻度只画在
> 屏幕左侧一段、方向还是左增右减，看着像「拖不动」。路径与实测数据见下一节「GR 参数盘的归属与
> 退回」。本节以下内容保留为当时的过程记录。

**现象**：理光 GR 页只有风格预设（影像控制），饱和度、影调、色相、对比度、锐度、暗角、颗粒这些参数没有入口。

**数据在哪**：GR 的参数只活在相机 GR 菜单的行模型里。`GrStylePanel.effect()` 把每一行读成一个 float、编码进 63 字节结构，预览（`CombineLutHelper` 的 GR LMT 树）与成片（`GrEffectTransport` 塞进 capture stage 与 SDK request）都是从这个结构来的。所以写设置库、写 DataKey 都不算数，必须让**行**动起来。

**Muse 的做法（已完成、已实测）**：自己不碰原厂参数区，画一个盘驱动那些行。

| 类 | 作用 |
|---|---|
| `gr/GrEffectValues` | 运行时按**形状**绑到面板行表（不硬编码混淆名）：钩 `HSScaleBar`/`SoftLightScaleBar.setScaleBarValueChangeListener` → 拿到监听器 → 监听器的字段里找「装着带 `DataKey` 字段的行模型的 List」= 行表；行模型里既不是 label/icon 资源、各行取值又不同的 int = 值字段。`set(参数, 值)` = 先走相机自己的行选中点击，再把值交给条的 int 回调；失败退化成「写行模型 + 通知 owner」。参数名来自每行自己的 `camera_gr_*` 标签资源。 |
| `gr/GrPanel` | 参数 chips + `PalettePanelView` 圆盘。两个轴（默认 `camera_gr_tone`/`camera_gr_saturation`），点 chip 换轴；拖动 → `set()`。 |
| `gr/GrParamDock` | 宿主：GR 模式下每 350 ms 看一次相机自己的 GR 菜单（`gr_effect_menu_layout`）是否在屏，在就 `GrPanel.build()` 挂到 decor 上、锚在快门上沿；菜单收起或切模式立即移除。不隐藏、不挪动相机任何视图。 |

**移植改动**：两个类照搬（`GrEffectValues` 的调试属性前缀从 `persist.omnicam.aura.*` 改为 `persist.omnicam.*`），`GrPort.installCamera` 里加一行 `GrParamDock.install()`。没有引入 Muse 的 `MasterPalette`（Opus 这条线没有调色盘那一整套），宿主是新写的 ~200 行。

**开关 / 诊断**（都在相机进程，改完重开相机生效）：

```
persist.omnicam.grdial=0            # 关掉参数盘
persist.omnicam.grdial.force=1      # 菜单判定不确定时强制显示
persist.omnicam.grset=camera_gr_saturation=8   # 远程把一个参数推到第 8 档（验证驱动链）
```

日志 tag `GrParam` / `GrEffects`：

```
GrParam:  GR parameter dial installed
GrEffects: gr panel bound: 11 rows, value=..., row list=..., drag=..., owners=...
GrParam:  dial docked: 11 parameters, dial 360px, block at 1319
GrEffects: set camera_gr_saturation = 8 (row 4 selected, then g); row now ...
```

没出现盘时会有 `GR views: ...`（每 8 秒一行，列出 `gr*`/`effect`/`seekbar`/`filter` 视图的尺寸与可见性）和 `GR menu up, waiting for the effect rows`，据此能分清「菜单没开」和「行表没建」。

**未验证（手机已撤，本轮只构建）**：盘是否随菜单出现、锚点位置是否压在取景画面上、11 项是否齐全、拖动后预览与成片是否一致。实机步骤：进 GR → 点风格入口 → 看 `dial docked`；拖圆盘看预览变化与 `set ...` 日志；拍一张对预览与成片；若没出现，先看 `GR views:` 里 `gr_effect_menu_layout` 与参数行的状态。

## GR 参数盘的归属与退回（实机复核 2026-11-29）

**结论：那套盘是 Muse 的，Opus 原本没有。已默认关闭。**

判断依据：

- Opus 的 `hook/palette/` 只有相册侧 `GalleryColorPalette` / `GalleryFilters` / `GalleryPaletteScope`，`mastercolor/` 只有 `MasterColor`；全项目除 `GrPanel` 自身外没有任何 `PalettePanelView` 引用
- 实机上那排参数 chip 用的是橙 `0xFF8A5A00` / 蓝 `0xFF14506E`，正是 `GrPanel.highlightChip()` 里的常量；中间那块方形点阵是 `PalettePanelView` 被 `newInstance` 后没拿到尺寸/配色
- Muse 侧 `GrPanel` 只由 `MasterPalette.openGrPalette` 调用，而它由 `persist.omnicam.aura.grpalette` 控制、**默认关闭**（源码注释：「Turn it on with setprop … and reopen」）

改动：`GrPort.installCamera` 不再无条件装 `GrParamDock`，改为只有 `persist.omnicam.grpalette=1` 时才装。默认路径下 `GrEffectValues` 的 `HSScaleBar` 钩子也不装，相机进程里不再出现 `GrParam` / `GrEffects`（实机确认：新进程 3827 行日志中零命中）。

**关闭后复核原厂参数面板，发现它是好的。** GR 页的完整路径：

```
理光GR 模式 → 右下「Post / 风格」按钮 → 风格条（Std/Posi/Nega/BW/Hi BW）
          → 风格条最左侧小图标（id: gr_edit，[51,1434][147,1530]）
          → 参数面板（gr_effect_menu_layout 上半部）
```

参数面板内容（`scrollView` 里 7 个 `jellyLayout`，各带 `valueTextView` + `nameTextView`）：

```
保存预设  重置  饱和度  色相  影调  对比度  对比度(亮部)  对比度(暗部)  锐度  明暗  清晰度  颗粒量  颗粒大小
```

点任一参数块 → `master_effect_menu_seekbar` 出现（[108,1290][972,1530]）+ 上方大数字 `master_effect_menu_value_text`，所选块出现 `selectView`。

实测三条链路都通：

| 检查 | 数据 |
|---|---|
| 数值会变 | 影调 -4 → +3；饱和度 0 → +3 → -4；色相 0 → -3 → 0 |
| 预览跟随 | 影调 +4 预览平均亮度 148.44，影调 -4 为 62.95 |
| 成片跟随 | 影调 -4 成片 52.67，影调 +3 成片 134.42（同一取景） |

**两个手感问题（原厂行为，不是这次改动引入）**：

1. 刻度只画在屏幕左侧一段（约 x 228–512），而 seekbar 自身宽 864；手指落在中间/右侧拖不动，观感就是「调不了」
2. 方向与直觉相反：向左拖增大、向右拖减小（值 +4 的游标在左，-4 在右）

进参数条后风格条会收起，`gr_filter_view` 消失；退出参数条即恢复。

## GR 参数条的两个手感问题：量到了，但改不动

实机测到的几何（`master_effect_menu_seekbar`，条宽 864，x=108，高 240，`dir=ltr`）：

```
state=2  scaleWidth=4  scaleMargin=18/75
collapsedScale      = 168..384   ← 刻度只画这一段（屏幕 276..492）
collapsedTouch      = 120..432   ← 手指只在这段里算数（屏幕 228..540）
collapsedMargin=36  collapsedWidth=240  collapsedScaleMarginStart=10
```

所以「拖不动」是因为**能用手指的部分只有屏幕 228–540 的 312 px**，落在中间或右侧完全不响应；「方向反」是因为这段的映射是左增右减。

试过的改法（都不成立，记在这里省得再试）：

| 改动 | 结果 |
|---|---|
| `HSScaleBar.setUiState(1)` 强制展开 | 无变化，`state` 仍是 2，几何四个值一字不变 |
| hook `getCollapsedScaleStartX/EndX`、`getCollapsedTouchStartX/EndX` 返回全宽 | 日志里读到 `collapsedTouch=0..864`，但**刻度和触摸都没变** —— 这四个 getter 只是给外部读的，`onDraw`/`onTouchEvent` 直接读字段 |
| 在条上点按（x=250/350/450/530） | 值一律不变（`-4`），只有**滑动**才生效 |

结论：这条是原厂 `HSScaleBar` 的折叠态，几何与方向都由内部字段算出，Java 层改 getter 影响不到它。要真正修，只有两条路：

1. **手势代理**：在 GR 页接管参数条区域的拖动，按屏幕 x 算档位，交给相机自己的 `ScaleBarListener`（`HSScaleBar$e` 的 int 回调）—— 视觉仍由原厂条画，方向与范围都由我们定。注意这条回调会反向触发行模型更新，必须有防抖，否则会像 Muse 的盘那样自我触发成百上千次
2. **移除折叠态**：反汇编 `getCollapsed*` 的调用方，找到让它以折叠态构建的那个开关（`setUiState` 的合法值里有 1 和 3，2 是默认），在构建时改成展开

两条都没做。当前代码里 `GrScaleBar` 只是探针（`persist.omnicam.grbar.mode` 默认 0，不动任何几何），保留是因为上面那张表的测量值以后还用得上。

## POP 鱼眼：能实现，缺的不是固件源码

Muse 当时的结论是「X8U 缺 `CNvFishEyeEdgeBlur`、缺 `fisheye_case`，所以做不了」。2026-11-29 在 7.006.352 上重新核实，四条里三条不成立：

| 环节 | X8U 现状 | 判定 |
|---|---|---|
| 相机 UI 与请求 | APK 里有 `setRetroFishEyeOpen`（`AbstractFilterSdk` / `IpuFilterSdk`）、`FishEyeTexturePreview`、`mbRetroFishEyeOpen`、`onRetroFishEyeOpenChanged`、`meta_retro_ccd_fisheye_open`，资源有 `ic_mode_fisheye`、`zoom_seek_bar_fisheye_normal/circle`、`camera_fish_eye_mode_default_value` | **齐** |
| 算法下发票据 | `/odm/lib64/libAlgoInterface.so` 里有 `Fish Eye Enable`、`Fish Eye Layer File Path` | **齐** |
| 决策配置 | `camera_unit_config` 已被模块以明文副本接管；**X9U 那份也没有 `fisheye_case`** —— 鱼眼不走独立 usecase，复用 `retro_camera_case` | **不缺** |
| 渲染库 | `/odm/lib64/libmsnativefilter.so` 里 `fishEye` 0 处，确实没有鱼眼着色器 | **缺，可补** |

关键否定：**X9U 原库同样没有 `CNvFishEyeEdgeBlur`**。Opus 在 X9U 上的鱼眼不是靠这个符号，而是 `tools/patch_msnativefilter.py` 往库里注入自研算法（`tools/algo/fisheye_glsl.py` 的 GL 着色器 + `fisheye_qsb.py` 的 18 份 QSB，加 `fisheye_base.S` 的汇编钩子读 `Fish Eye Layer File Path`、上传底座纹理）。所以「缺新固件的鱼眼源码」这个前提本身不成立。

X8U 的库能不能打同一套补丁 —— 两个库同源：

| | X9U 原库 | X8U 库 |
|---|---|---|
| 大小 | 7,989,184 | 7,994,192 |
| `#version`（GLSL 文本） | 4 处 @ `0x8c68e`/`0x8de15`/`0x8e647`/`0x8e655` | 4 处 @ `0x8c6ce`/`0x8de64`/`0x8e696`/`0x8e6a4` |
| zlib 块（QSB） | 605 | 595 |
| `CNvCompoundLut` / `ParamSet` / `RenderEffectYuvGps` / `GetCompundLutGraphicsPilelineUbo` / `CNvComputeRenderer` / `MsRenderHardwareBuffer` / `CNvSurfaceBlur` | 136/223/9/4/50/3/10 | 120/164/5/4/44/3/8 |

框架一模一样，偏移只差 0x40–0x50。**能做**，缺的是「给 X8U 的库重做一份补丁」，不是固件源码。要做的事：

1. `tools/refs.py` 加 PJK110 基线（库已拉到 `work/fisheye/libmsnativefilter_pkj110.so`，md5 `05e48c47…`，与设备 `/odm` 一致）
2. 重定位 18 个 QSB blob（按 zlib 头 + 解压后 `#version` 扫描），以及 `YUV_GPS` / `CALC_COORDS` / `EDGE_BLEND` 三个文本 blob
3. 重定位 `fisheye_base.S` / `soft_focus.S` 里的绝对地址与 `SOFT_SITES` 机器码断言
4. `post-mount.sh` 的 PKJ110 分支：现在主动 `detach_if_bound` 掉这个库（防 X9U 库污染），要改成绑新补丁库
5. 底座 `payload/meishe_lut/fisheyelayer.rgba.bin` 已有，`libAlgoInterface` 的 `Fish Eye Layer File Path` 可用

风险两条：X8U 的 `libAlgoInterface` 有字符串但未必真下发（要实测 `Fish Eye Enable` 的值），以及 X8U 的 `MsRenderHardwareBuffer` 调用链是否与 X9U 一致（决定预览与成片是否都走同一条鱼眼路径）。

### 实机验证（2026-11-29）：预览直接可用，成片仍不带鱼眼

库里没有鱼眼不代表要重打补丁 —— X9U 那个打好补丁的库**可以直接用在 X8U 上**，接口层面是超集：

| 检查 | 结果 |
|---|---|
| X8U 独有、X9U 库没有的 `Ms*`/`Nv*`/`CNv*` 导出 | **0 个** |
| X9U 多出来的 | `MsCreateRenderCoreWithOption`、`MsGetEffectFloatValue`、`MsSetFacePoints` |
| `DT_NEEDED` | 两边一致：libEGL/libGLESv2/libz/liblog/libm/libdl/libc |

所以只要 bind 一次：

```
cp module/payload/algo/libmsnativefilter.so /data/local/tmp/
chmod 644 /data/local/tmp/msnf_x9u.so
toybox chcon u:object_r:same_process_hal_file:s0 /data/local/tmp/msnf_x9u.so
mount -o bind /data/local/tmp/msnf_x9u.so /odm/lib64/libmsnativefilter.so
setprop persist.omnicam.aura.fisheye 1     # 打开鱼眼入口
```

`persist.omnicam.aura.fisheye` 生效后，POP 页滑动模式栏就出现「无 / 鱼眼 / 柔光」，选鱼眼**预览立刻是完整的圆形鱼眼**（球面畸变 + 圆的边缘暗角 + 自动切 0.6x），实机截图确认。拍照也正常。

**注意这个属性还会连带放出原厂的「更多 → 鱼眼」模式磁贴**（`mode_id 29`，`op.e` 在
`com.oplus.feature.fish.eye.support` 为真时插入 `mode_info`）。X8U 没有 `fisheye_case`，
`dm.p3` 建模式对象后会一直等一个不存在的 usecase，**点下去卡死约 28 秒**。2026-12-03 起
`PopFisheyeSupport` 把这条配置键**恒定答 false**（opt-in 时也一样），并每次启动清掉
`mode_info` 里的 `mode_id 29`；POP 自己的镜头开关走 `com.oplus.camera.retro.fisheye.enable`，
不受影响。

**成片仍然没有鱼眼**，与 Muse 时的现象一致。当前证据：

- 拍照日志里 `PopFisheye: capture metadata carries KEY_RETRO_FILTER_FISH_EYE_ENALE = true`、`renderer fish-eye -> 1/1 contexts`、`capture tag carries mRetroFilterFishEyeEnable/mbFishEyeEnable` 都是成功的
- 但同一行紧接着：`ccd fisheye key failed: java.lang.NoSuchMethodError: com.oplus.ocs.camera.common.util.ApsRequestTag#setParameter(RequestKey, Boolean)` —— **X8U 的 ApsRequestTag 没有这个方法**
- 预览参数里 X8U 用的是 `retro_ccd_fisheye_open`（`IPU_BaseProcessUnitSDK.setProcessParameter`），不是 X9U 的 `Fish Eye Enable`；整个 logcat 里 `Fish Eye` 一次都没出现

也就是说：X8U 的鱼眼开关是 `retro_ccd_fisheye_open` 这套，预览生效靠模块直接给美摄设值，而成片走 APS，写的却是 X9U 的 key —— X8U 的 APS 不认。下一步要么把 X8U 的 capture key 找出来写进去，要么在 `libAlgoInterface` 里补上读取。

**不要再换 `libAlgoInterface.so`**：把 X9U 的 78 MB 版本 bind 上去后，相机能起、预览正常，但**快门完全不出图**（连拍两张都没有新文件）。杀掉占用进程回滚到原库后拍照立刻恢复。占用者是 `cameraserver` 和 `com.coloros.gallery3d`，回滚要先 `am force-stop` 相机、再 kill 这两个进程才 umount 得掉。

## 鱼眼"成片"的真相：成片被换成了"原片+滤镜表"容器（2026-11-29）

用户给的两个文件信息是判断入口：

| | 鱼眼成片 | 普通照片 |
|---|---|---|
| 相册信息 | `1P · -1 × -1 · 118 MB · JPEG`（无相机信息，预览黑） | `18 MP · 3408 × 5488 · 4.2 MB · JPEG` |

把 118 MB 那个文件拆开，它不是 JPEG：

```
0x00000000  16 bit 平面数据（111,814,676 B）—— 常量 0xd200/0x007f 交替，不是图像头
118,370,803 FF D8 FF ...                       —— 里面才是一张 5888×4416(26 MP) 的 JPEG
124,926,7xx polaroid_sdr.mslut  （约 6.5 MB 的滤镜表）
文件尾       [{"length":228,"name":"filter.info","offset":228,...},
             {"length":6555899,"name":"src.image","offset":6556127,...},
             {"name":"watermark.params"...}] + 魔数 jxrs + 版本
```

也就是 POP 的**非破坏性格式**：`filter.info`（滤镜配方）+ `polaroid_sdr.mslut`（滤镜表）+
`src.image`（**未滤镜的 26 MP 原片**）+ `watermark.*`。相册读不懂这个容器头，只能报
`1P / -1×-1 / 118 MB`。容器里的 `src.image` 是**没有鱼眼、也没有 LUT 的原片**——所以
"鱼眼成片没效果"不是渲染没生效，而是**滤波后的像素从来没有写进这个文件**。

对同一场景、同一风格（POP / Inst 胶片 / 0.6x）做的对照：

| 时间 | 鱼眼 | 快门后立即 | 30 s 后 |
|---|---|---|---|
| 09:34:08 | 开 | — | 124,927,421 B（容器） |
| 09:37:43 | 开 | 4,440,165 B（正常 18 MP JPEG） | 124,860,393 B（容器） |
| 09:39:34 | 关 | 4,390,174 B | 4,390,174 B（不变） |
| 09:40:55 | 开 | 4,358,587 B | 4,358,587 B（不变） |
| 09:42:27 | 开 | 4,342,466 B | 4,342,466 B（不变） |

结论：相机先写一张正常的 18 MP JPEG，**之后**才在某个分支把文件回写成 118 MB 容器；
回写不是每次鱼眼拍摄都发生（5 次里 2 次），但一旦回写，成片就是那份"原片+滤镜表"。
容器里的原片是 5888×4416 = 26 MP，与模块的 25 MP 解锁档一致，所以触发点大概率是
26 MP/高像素分支，而不是鱼眼本身——鱼眼只是把拍摄带上了那条分支。

### 顺带核清的静态链路（X8U 相机 7.006.352）

- 鱼眼开关是 `p9/e.x0`（`key_retro_ccd_fisheye_open`），开关可用性由
  `cg.v.i4()` 决定：`retroCamera` 模式 **且** `CameraConfig.d("com.oplus.camera.retro.fisheye.enable", false, true)`。
  所以模块把这条 key 答 true 之后，POP 页的鱼眼按钮是**原厂 UI**，模块没有再画。
- 拍照元数据里写 `meta_retro_ccd_fisheye_open` 的只有 `hh.z2.r(ImageData)`（实时照片/成片帧），
  值来自 `hh.p1.A0`，而 `A0 = hh.e2.x(p1.z0)`，`e2.x` 要求 config + `ka.l0.C()` + `p1.z0`。
- 另一处 `setRetroCcdFisheyeOpen` 在 `FilterIpuAdapter.drawFrame`，参数是
  `IpuFilterSdk.mRetroFishEyeOpen`。实测**成片根本不进这个 IPU 单元**：
  `logcat` 里 `is_image_mode, true` 一条都没有，`IPU_FilterProcessUnitSDK.processImage`
  全是 `is_image_mode, false` 的预览帧。所以给 `FilterProcessParameter.setRetroCcdFisheyeOpen`
  强制 true（本次已加，日志 `IPU still fish-eye flag false -> true`）对成片无效。
- 真正的成片鱼眼在 `libAlgoInterface` 里：它有一套完整的 `AlgoFisheye`
  （`fisheyeRegister/fisheyeProcess/AlgoFisheye::init`），参数名是
  `Fish Eye Enable` 和 `Fish Eye Layer File Path`（和 `LightFlow Ratio`、
  `Neutral CCD ProMist Lut Path` 同一张表）。这两个名字是**引擎自己按字符串比对的**，
  相机 dex 里没有对应常量（APS SDK 在 dex 之外的容器里）。
  已经加了按名字造 `ApsParameters$Key` 再 `setParameter` 的注入，但 X8U 的
  `ApsParameters$Key` 构造器第 2 个参数是 `int`（类型码），当前注入还差这个类型码。

### 拍照 ISZ 结案：X8U 从来没有生效过，Muse 当年也是这样（2026-11-29）

用户记得"Muse 版 ISZ 是好的"。翻 Muse 源码（`OmniCam-Muse-main`）得到的答案是：
**Muse 也从来没让 ISZ 生效，只是没崩。**

- `ModuleSettings.java` 里 `case PHOTO_IZOOM` 的默认值是 **false**，注释写得很清楚：
  "The app side of this turned out to be deliverable but inert: the request tags and the HAL's own
  session parameters both reach the camera (measured 2026-10-31), and a 2.5x still is still read
  from the full sensor, so the gate that remains is inside the HAL."
- Muse 的 `PhotoIzoom.java` 与 Opus 这份逐行同源（唯一差别是 Opus 加的元数据保护与诊断日志），
  也就是说当年那套 `EnableInsensorZoom` 会话参数在 7.006.123 上**只是没效果、并不会崩**。
- 现在的相机是 **7.006.352**：同样的会话参数会让每次快门在 `ApsTotalResult.getMetaValue`
  里 SIGSEGV（`CaptureImageThr`，墓碑 11-29 10:58 与 11-28 同一签名）。所以"打开 ISZ 就闪退"
  不是移植写错，是相机升级后这条废弃路径变成了致命路径。

**处置（已上机验证）**：

| 位置 | 改动 | 效果 |
|---|---|---|
| `ModuleSettings.defaultFor` | `PHOTO_IZOOM` 在 PKJ110 上默认 false | 新装/清数据不再自动打开 |
| `PhotoIzoom.install()` | PKJ110 且未设 `persist.omnicam.photoisz.force=1` 时直接不安装 | 打开设置也不会注入 |
| `PhotoIzoom.layer()` | PKJ110 上拒绝 `both`/`session`，一律回落 `request`；要重开必须 `persist.omnicam.photoisz.unsafe=1` | 遗留属性不会再把相机打崩 |
| `OtherModesScreen.kt` | "拍照 ISZ 传感器内变焦" 置灰、不可点，副标题写明"本机不可用…（仅 X9 Ultra 支持）" | 设置页不再提供这个开关 |

实测：`layer=both` 的遗留属性下启动相机，日志 `session skipped: layer request`，拍一张
3.5 MB 成片，进程不重启。

### 状态页"KSU 模块 未挂载"是误报（2026-11-29）

`Diagnostics.moduleMounted()` 原来只比对 `/odm/lib64/libAlgoInterface.so` 与 `/odm/lib64`
的 `st_dev`。但 `post-mount.sh` 的 PKJ110 分支**故意保留原厂 `libAlgoInterface.so`**
（"X8U keeps its stock algo libraries"），于是挂载完全正常的 X8U 也一直报"未挂载"。

现在改成两路探测：`/odm/etc/camera/config/camera_unit_config`（两个 profile 都会 bind）
**或** `libAlgoInterface.so` 任一来自其它设备即视为已挂载。实测状态页显示
"模块已挂载 / 正常"。

### 人像模式默认 1×（原来是 3×）：真正的决定点是 CameraConfig 的默认值（2026-11-29）

现象：切到人像，默认落在 3×（f/5.0 长焦），需要手动点 1×。

**根因**不在任何 UI 状态里，而是相机每次初始化人像页时现问一次配置：

```
DataManager.b(p9.e.v /* pre_key_portrait_zoom_value */,
              Float.valueOf(CameraConfig.j("com.oplus.portrait.zoom.value.default", false)))
```

`CameraConfig.j` 对这个 tag 返回 **3.0**，所以页面一构建就是长焦。

**最终实现**（`hook/portrait/PortraitZoom.java`）：

| 手法 | 作用 | 结论 |
|---|---|---|
| hook `CameraConfig.j(String, boolean)`，该 tag 返回 1.0f | 让初始化读到的默认值就是 1× | **决定性**，一进就是 1×，无跳变 |
| ~~hook `DataManager.b(DataKey, Object)`，该键读出来改写为 1.0f~~ | 曾用来兜住"存储里已有旧值" | **已移除**：整场实测 0 次命中，见下节 |
| 进入人像后 60 ms 点一次 1×（菜单未就绪则 600 ms 重试） | 最后兜底 | 实测返回 `taken: false`，不承担主路径 |

**走过的弯路（都已回退，别再试）**：

1. **hook 缩放菜单 `o2.Y(float, boolean)` 改写参数** —— 相机进入模式时**不走**这个入口，
   日志里连一次 `entry push` 都没有，只有兜底点击生效。
2. **直接写 `DataManager.g(DataKey, 1.0f)` 改存储** —— `DataManager.c(DataKey)` 读回来一直是
   1.0（不是真实 zoom），写完对本次进模式没有任何影响。
3. **在模块安装（Application 启动早期）写 DataManager** —— **把相机搞黑屏了**：
   `DataManager.getInstance()` 被提前拉起，打乱初始化，`mCurrentFocus=null`、SurfaceView 全黑，
   只剩状态栏。去掉该写入后恢复正常。**存储只读不写**是这条线的硬约束。

**验证**（真机 PKJ110 / 7.006.352，逐张截图确认）：

| 场景 | 结果 |
|---|---|
| 照片 → 人像 | 1×、f/3.5，无 3× 中间态 |
| 人像手动点 3× | 3×、f/5.0，2 秒后不回弹 |
| 3× 状态下切走再回人像 | 直接 1×、f/3.5 |
| 关闭钩子（`persist.omnicam.portrait1x=0`） | 回到 3×（对照组，证明是钩子在起作用） |

开关：`setprop persist.omnicam.portrait1x 0` 关闭；留空即开启。

### 热路径与性能（3.1.2）

人像这个 tag 不是只在进模式时读一次：**预览每帧都在问**。实测进入人像后
`CameraConfig.j("com.oplus.portrait.zoom.value.default")` 稳定在 **24–25 次/秒**，
也就是说这个 hook 落在帧路径上。3.1.1 里每次改写都写一行日志，代价是双份的：

- 每秒 25 次 `XposedBridge.log`（socket 到 LSPosed 守护进程）＋ `Diagnostics.record`
  （每次新建 `SimpleDateFormat` 并抢全局锁）——全在 UI / 帧线程上；
- 实测一分钟内写了 1440 行 `PortraitZoom`，把 600 行的诊断环整个冲掉，状态页里再也看不到
  别的模块日志。

3.1.2 的处理：

| 改动 | 原因 |
|---|---|
| 只 hook 精确重载 `j(String, boolean)`，找不到才回退 `hookAllMethods` | 不必给 int / Object 重载也挂一层 dispatch |
| 日志按"每次进入人像一行"去重（`told` 在离开模式时复位） | 帧路径上不再有 I/O |
| **删掉 `DataManager.b(DataKey, Object)` 的读取 hook** | 全场景 **0 次命中**：该 tag 已经把 1.0 喂进存储，手动 3× 后切走再回人像也是直接 1×（去掉它实测行为不变）。它却挂在相机最热的取值方法上，纯开销 |
| `Diagnostics.record` 的时间戳改 `ThreadLocal<SimpleDateFormat>` | 所有模块日志共用，原来每行都新建格式化器 |

验证：进入人像 → 4 秒内 `PortraitZoom` 只有 2 行（`entered 人像` + 一次 `3.0 -> 1.0`），
3.1.1 同一动作约 100 行；照片 → 人像、手动 3×、3× 切走再回 1× 三种场景截图复核不变。

## 大师模式调色盘入口

大师页原厂不给调色盘入口：palette 的门 `l0.h0(String)` 只认 common/portrait/night。
3.1.9 之前放行 `professional` 会让整页走调色盘分支却没有 LUT 表、**预览整体变灰**，所以那时候的结论是
"门不能动"。3.1.10 查清之后这个结论要加个前提：**灰是因为只放了门、没有同时把 `z(boolean)` 置上**，
`m[5]` 还是 "0"，native 进了 palette 分支却没有表。现在三件事一起做，见下面「成片不上色」。
入口仍然是自己挂——**不能重写面板**，Muse 那条 5091 行的路就是重写 presenter，布局永远差原厂一截。

现在的做法（`local.jiege.hook.master.MasterPalette`）：

| 事项 | 做法 |
|---|---|
| 入口 | 模块自绘 `ImageView`，圆底借原厂 `camera_menu_right_enter_button` 的 background（拿不到才退回 `OVAL + 0x33000000`），**尺寸直接取原厂图标的 `getWidth()`**（这台 96px） |
| 位置 | 夹在 **滤镜**（`camera_menu_right_enter_button`）与 **灵感构图**（`ai_composition_switch_button`）中间，右边缘与原厂图标对齐 |
| 为什么不能"秒出"后来又能了 | 相机的图标是在它自己的布局里定位的，按计时器（120ms tick）去量坐标必然晚一两帧——看到的就是"先挤在一起、过一会才分开"。改成 **`OnPreDrawListener`**：每帧绘制前用**布局坐标**（`getTop()`，不含 translation）算一次并写回，和相机同帧生效 |
| 间距 | 原厂两颗图标之间只留了 **66px**（不是 114px：那是老版本读数），96px 的圆钮塞不进去。现在只把 **滤镜**往下推 `composeBottom + 6dp + size + 6dp - filter.getTop()`（实测 48px），**灵感构图一个字节都不写** |
| 不动 EV 条 | 那根 EV 条也是模块自己加的（`QuickRuler`，`QuickRulerView`），它本来就在 灵感构图 上方留了 54px。**不要**去 translate 它：它由自己的 pre-draw 逻辑定位，外面改它只会打架，而且它在页面刚起来那几秒还没有坐标 |
| 离开大师页 | 只还原**我们写进去的那个值**（等于 `filterNudge` 才清零）。原厂在 POP 等模式自己也会用 translation，无脑清零会让 灵感构图 抖——POP 那个"晃几下"就是这么来的 |
| 进入大师页 | 连读两帧才动手：切模式那一帧 `preview_talkback` 的描述还是旧的 |
| 模式判定 | **不要只看 `preview_talkback` 的 contentDescription**：开了哈苏超清它读作"哈苏超清模式后置摄像头预览"，滤镜面板一开连左侧入口都藏起来，所有文本线索同时失效。改判 `camera_menu_left_switch_button`（照片模式那里是美颜）或 `master_effect_menu_layout`，并且滤镜面板 show 的那一刻就把结论存下来（`panelMaster`） |
| 模式栏隐藏 | 模式栏是 **`headline_view` / `headline_background`**（0,2121-1080,2241）。**`oplus_menu_bottom` 不是模式栏**——它是 ⋮ 快捷菜单的容器，把它设 VISIBLE 会留下一个空方框（没有图标），这也是 3.1.8 调试中用户看到的"莫名其妙的方框" |
| 模式栏恢复 | 返回箭头退出滤镜不走 `hideAnimated`，所以 `panelOpen` 会一直停在 true、模式栏永久消失。每帧用 `filterPanelUp()` 复核，面板真不在了就自己清 |
| 与滤镜联动 | hook `FilterMenu.show` / `hideAnimated`（`FilterPresenter.showMenu` 是唯一调用方），点滤镜 → 调色盘一起出来，点完成一起收 |
| 收起 | 点取景画面即收（`layer` 里铺一张透明 scrim），scrim 下沿停在**快门上方** `dp(8)` 处——滤镜面板会把快门顶到 1554-1752，整块铺满的话快门就点不到了 |
| 写值 | `Lut3dDataManager.t(影调, true)` + `A(饱和度, true)` 驱动预览，`DataManager.g/h` 普通 key 与 tagged key（tag=`professional`）管成片；拖动按 70ms 合并一次重建 |

### 调色盘总开关

设置页「交互」第一组「调色盘」新增开关（键 `ModuleSettings.PALETTE = "palette"`，默认开，**相机进程启动时读**，
改完重开相机生效）。这一版调色盘只有三处：大师的自绘圆盘，以及照片、人像的原厂调色盘，所以关掉只掐两个安装点：

| 关掉后 | 行为 |
|---|---|
| `PaletteFeatureSwitch` 不安装 | `com.oplus.feature.color.palette.support` 保持原厂 false → 照片 / 人像的原厂调色盘入口消失 |
| `HighPixelSupport` 的两个 palette 键回 false | `...color.palette.support` / `...palette.texture.support` 是世界通用的查询，`CameraConfig` 会缓存且照片、人像同样读，只掐 X10 那边会出现"关了还看得见" |
| `MasterPalette` 不安装 | 大师的圆钮、`FilterMenu` 联动、成片侧 `MasterStill` / `LutProbe` 一起不装 |
| `X10FilterPort` 跳过三个 palette 钩子 | seekbar 配色、按滤镜配色、`aps_algo_color_palette` 提交都随入口一起去掉；X10 滤镜本身照常 |

哈苏超清不受影响：它的滤镜行是 Opus 自己的 `HighPixelFilterRow`，只在 `HighPixelEffects` 的 palette 半个身位上跟随开关。
原先的 `persist.omnicam.palette` / `persist.omnicam.masterpalette` 仍保留，作为排查时的单点逃生门。

### 成片不上色：真正的门在 `l0.h0`，不在写值（3.1.10/536 结论）

先把 3.1.8 那段记的结论修正掉：3.1.7 那次"chroma 3.0 = 修好了"是**假阳性**。影调/饱和度那一对
本来就会被原厂直接当成 `iSaturation/iContrast` 送进 APS，`-100/-100` 自己就能把画面洗成黑白配
chroma≈3，跟调色盘 LUT 一点关系都没有。这也是"预览有时太鲜"的来源——没走 LUT 时这一对是**裸**
起作用，强度和调色盘的预烘焙 look 完全不是一回事。

真正的链路（对 `classes.txt` + `classes12.txt` 反汇编逐条读出来的）：

```
l0.h0(capMode) = CameraConfig.d("com.oplus.feature.color.palette.support")
                 && (capMode == "common" | "portrait" | "night")
```

- `Lut3dDataManager.f(IILjava/lang/String;)Z` 用它的结果决定两件事：
  0x9a `if-eqz v14, 00d4` —— 假就走**不带 palette 目录**的 `CombineLutHelper.init(...)`，
  真才走 `init(a0,b0,c0,x,y,"/odm/etc/camera/basictone/palette")`；
  0x137 `if-eqz v14, 017e` —— 假就走不带 `String[]` 的 `process`，真才写 `m[5]=X`、`m[6]=Y`
  并调 `process(IIIIFFF[Ljava/lang/String;[I)`。**palette 的 9 张 SCLut 只有这条分支会装载。**
- `p()`（`updateBasicToneData`）里 `h0` 为真时要求 `X`（mPaletteFlag）也为真才 `process`，
  `X` 假就只打一行 `palette branch skip process ... paletteFlag: false` 直接返回。
- `X` 全 build 只有三个写入点：构造函数、`m()`（重置）、`z(boolean)Z`；而 `z` 的真实调用方在
  **classes12.dex**（`cg.v.m5(Z)V`，日志 tag `FilterPresenter`，方法名 `updatePaletteLut3dParams`），
  之前只在 `classes.txt` 里搜自然会得出"没有调用点"的错误结论。

实机日志对得上：`initializeBasicToneEnv` 一次都没出现（说明 `f` 走的是 `h0` 为假的分支），
`reserved[0..6] is empty` 各 27 次（说明 `m[0..6]` 全空，`iPaletteFlag` 只能算出 0）。
所以大师页成片不上色的根因是：**模式白名单里没有 professional，palette 表从来没装载过**，
写多少影调/饱和度都只是在裸调 `iSaturation/iContrast`。

#### 3.1.10 的做法（`MasterPalette.bindPalettePath`）

三件事必须**一起**做，少一件就是之前的两种情况（灰屏 / 不上色）：

1. `Lut3dDataManager.z(true)` —— 同时写 `X` 和 `m[5]="1"`（反射按 `(boolean)Z` 找，方法名就叫 `z`）；
2. 重放 `f(N=-1; P=-1; f(capArg1, capArg2, capMode))` —— `f` 的两个 int 参数与上次相同会直接
   `return 0`（0x62-0x6b），所以先把 `N`/`P` 清掉；这一步才真正装载 palette 目录；
3. `p()` —— 用新的 `m[5]` 重算 LUT 表。

`l0.h0(String)` 的 hook **只在 `paletteArmed` 为真时**返回 true：arm 只发生在"大师页 + 影调/饱和度
非 0"，离开大师页（`updateColumn` 里 `master==false`）或 `close()` 时 `disarmPalette()` 立刻
`z(false)+p()` 交还，否则 `m[5]="1"` 会跟着跟进照片模式，把普通照片也套上调色盘。

开关（改完 force-stop 相机生效，不用重刷）：

| `persist.omnicam.palettepath` | 行为 |
|---|---|
| `2`（默认） | 上面三件全做 |
| `1` | 只做 1、3（上 `X`，不动门）——用来判断"门"到底是不是必须的 |
| `0` | 完全等同 3.1.9，只写影调/饱和度 |

日志（`logcat | grep MasterPalette`）看三个词就够：

- `palette flag <- true changed=true X=… m5=1` —— 1 步成功；
- `tone env rebuilt cap=professional -> true` —— 2 步成功（`-> false` 说明 `f` 还是提前返回了）；
- `tone env p … X=true m5=1` 后面紧跟 `iPaletteFlag = 1` —— 成片那趟真的吃到了。

另：`persist.omnicam.palettebt=1` 与 X10 后端仍是前提，`apply-now.sh --check` 应报
`palette backend: 1 bound`，`/odm/lib64/libBasicTonePhoto.so` 的 md5 应等于
`module/payload/lib64/libBasicTonePhotoX10.so`
（本机 `a450fd613bdac306716073e14fd8db38`，591552 字节，bind mount 到 `/odm/lib64/libBasicTonePhoto.so`）。

### 旧记录：3.1.8 的"持续补写"（已作废，保留原因）

现象：调色盘拖到黑白，预览是黑白，拍完相机自己弹的缩略图也带色，相册大图是原色。
当时的修法是 `dismissOverlay()` 后 350ms/900ms 补写 + 800ms `keepAlive()`。
补写确实能让"极值"进成片（影调 -100/饱和度 -100 → chroma 3.0），但那是**裸饱和度**的效果，
把这一对当 LUT 坐标用时反而更鲜，所以整段在 3.1.9 撤掉了。不要再搬回来。

实测（3.1.7/533）：切到大师 → 0.5s 内三颗图标已就位且此后不动；切到 POP → 灵感构图 位置不变；
点入口开盘点 / 点画面收起都正常；成片带调色盘影调（`convertBundleToBasicToneParams tone=…`）。

## 上游 3.3.0 / 3.4.0 的合并范围（2026-12-07）

上游 `benbaobaoshigemi/OmniCam-Opus-Oss` 的 `v3.3.0` / `v3.4.0`（共同祖先 `6a31538`，本地 77 个提交对上游 2 个，
重叠文件 21 个）已经合进本地线，但**原生的大师色彩 / 柔光 / 风格这一簇整体退回合并前**——它在 X8U 上会坏：

| 症状 | 合并后 | 合并前（本地 3.2.02） |
|---|---|---|
| 大师模式**预览发灰** | 出现 | 正常 |
| 大师模式**调色盘调色不生效**（`MasterPalette: tone env … O=false X=false Y=false m5=null`，重建返回 false） | 出现 | 正常，`O=true` 且 `m5` 有值 |

A/B 做法：把合并前的提交（`local-before-merge`）版本号抬到 630 编一版装上 —— 两样都正常；换回合并版即复现。
先单独回退 `soft_light.cpp` 不行（上游新加的 `softLightCaptureProProc` 被其它文件引用，链接失败），
所以按整簇回退：

- 原生：`app/src/main/cpp/{master_color,master_core,master_math,master_style,master_engine,master_styles,style_hncs,style_m9,style_m240,style_m10r,soft_light,film_proproc,gr_basictone,native_hooks,CMakeLists}` 及 `hncs_hdrt.*` 恢复为合并前
- 上游新增的原生文件删除：`hdr_master.*`（由 `hncs_hdrt.*` 改名而来）、`leica_wb/leica_frame/leica_capture/leica_preview_gl/leica_shoulder`、`style_log.cpp`
- Java：`hook/mastercolor/**`、`hook/softlight/**`、`hook/master/**`、`hook/gr/**` 恢复为合并前；删除 `LeicaAwbSampler`、`LeicaAwbSmoother`、`SoftLightPreview` 及其在 `ModuleEntry` 的安装

**仍然保留的合并内容**：相册侧（`GalleryColorPalette` 的 `hdr_transform_data` 只对调色盘/滤镜单元清空、`GalleryMoreSeries` 的 Leica 水印背景色逻辑）、`payload` 里新增的 23 个 `log_*` LUT、`module/*.sh` 的上游改动、`docs/MODULE.md` 的上游重写文本、符号表新增的 6 个条目。

结论：上游这条线的原生大师色彩重写面向 PMA110，X8U 上跑不通；要再合，得先让它能在 X8U 上跑，否则只合 Java/payload 部分。

### 复审：上游原生簇到底坏在哪（2026-12-07 晚，二分实测）

用机器可读的判据做二分（`MasterPalette: tone env f <a1>_<a2> cap=<mode> -> <result> … O=… m5=…`：
好版本 `-> true` / `O=true`；坏版本 `-> false` / `O=false m5=null`），基线是合并提交 `073bb9a`：

| 变体 | 内容 | 结果 |
|---|---|---|
| B | 只把 `soft_light.cpp` + `film_proproc.cpp` 换回本地，其余全上游 | 仍坏（`f -> false`、`O=false`）→ 柔光不是原因 |
| C | 只把 Java `mastercolor` 组换回本地（`MasterColor.java`、`MasterPhysicalVignette.java`，删 `LeicaAwbSampler`/`Smoother`），原生全上游 | 刚进模式不灰、**调色盘不生效**；**重启相机后变灰**；随后相机 ANR |

结论：**上游那套原生实现（大师色彩 / HDR 尾 / Leica AWB / 柔光）在 X8U 上不能整体合并** —— 它让 tone env 无法 arm（调色盘失效），重启后预览变灰，并且能把相机挂死（ANR）。这与 Muse 记录的变灰机理一致（`docs/LIVE_PHOTO_GR_MISMATCH.md` §19：预览 render LUT 的 `lutTask` 需要约 1 秒窗口，env 被过早抢走就不再重试 → 预览灰），只是这次抢 env 的是上游那套自己的预览/采样路径。

静态审查里能直接看到的 X9 专属写法（合并时必须挡住）：

- `gr_basictone.cpp`（上游）把 cache key 写成 `object + 0xeb0` —— 那是 **X9** 的偏移；X10 后端上 `+0xeb0` 紧挨 SC 节点计数，写 `-1` 会让一次分配变成约 16 GB（本仓库注释里已写明）。
- `master_lut_slots.cpp`（上游）用 X9 的槽偏移 `0xd48 / 0xd50 / 0xd58`。
- `LeicaAwbSampler` 三个 JNI（`nativeBeginPass` / `nativeEndPass` / `nativeDrain`）+ `leica_wb.cpp` / `leica_capture.cpp`，并且 `MasterColor.syncAwbSampler()` 在**每次 `Lut3d.load`** 上跑。
- `master_core.cpp` 的 HDR 尾 + `hdr_master.cpp`（由 `hncs_hdrt.cpp` 改名）+ `gr_basictone.cpp` 里新增的 `hdrTransformProcess` / `hdrTransformRefProcess` 包装（按线程发布帧指针）。
- `soft_light.cpp`（上游）新增成片 ProProc 钩子 `softLightCaptureProProc`（由 `film_proproc.cpp` 调用）。

因此维持现状的合并范围：**保留**上游的相册侧（`GalleryColorPalette` 的 `hdr_transform_data` 范围、`GalleryMoreSeries` 的 Leica 水印背景色）、payload 新增的 23 个 `log_*` LUT、`module/*.sh` 的上游改动、`docs/MODULE.md` 的上游文本、符号表新增的 6 个条目；**不合并**原生簇与 `mastercolor` / `softlight` / `master` / `gr` 这四个 Java 目录的上游版本。

要拿上游的新功能（Leica AWB 采样、`style_log` 风格、HDR 尾），只能**逐个移植到本地的 X8U 感知实现上**，每个都过一遍上面的判据（`f -> true` / `O=true`）并确认无 ANR。

## Leica AWB 移植（3.5.0）：三个 Leica 风格走 sensor 路径

上游 3.3.0/3.4.0 的原生簇整体不能合到 X8U（tone env 无法 arm、重启后预览变灰、相机 ANR，见上面的二分记录），
但它里面的 Leica AWB 是**可以分阶段拆出来移植**的。3.5.0 完成了阶段 1、2，阶段 3 未做。

| 阶段 | 内容 | 状态 |
|---|---|---|
| 1 | `leica_wb.h/.cpp`（M9 / M10-R / M240 固件 AWB、dual-DCP bridge、2-D HueSatMap、Planckian 表），纯数学、平台无关；`tools/leica_wb_test` 是设备端自测 | 已合入 |
| 2b | `SceneLens` 增加镜头 ColorMatrix（`scene.bin` v2），`loadScene` 同时认 v1/v2；`sceneLensProfile()`、`Key::cameraGain`；`master_style.h` 增加 `HdrTail` / `sensorInput()` / `hdrTail()`；`leica_frame.*`、`leica_shoulder.h` | 已合入 |
| 2c-1 | `bake()` 的 sensor 分支（逆 CCM + 撤销帧 AWB 增益）、`sensorHeadroom()`、`hdrTailOf()` | 已合入 |
| 2c-2 | Key 带上帧的 AWB 增益：成片侧由 `masterColorCaptureInfo` 从 `android.colorCorrection.gains` 读；预览侧由 `MasterColor.java` 写 MCOLKEYA（读取端同时认 MCOLKEY9） | 已合入 |
| 2c-3 | 三个 Leica 风格按 sensorInput 重写：M10-R（195 行）、M240（207 行）、M9（270 行，带黑白）；对应的 look 文件换成上游版本（都去掉了 `grayCode`，M9 增加黑白表） | 已合入 |
| 3 | `leica_capture.cpp` 的 ProProc 窗口采样 + `leica_preview_gl.cpp` + Java `LeicaAwbSampler`（3 个 JNI）/`LeicaAwbSmoother` | **未做** |

现在的能力边界：

- 白平衡 `wb=0`（帧自身白点）可用；`wb=1`（固件预设）与 `wb=3`（手动色温）需要的 `m9_awb_p3.bin` / `m240_awb.bin` / `m10r_awb.bin` 已在 payload 里；**`wb=2`（固件 AWB 平面点）不可用**，等阶段 3。
- `hdrTail()` 这条 HDR 主链没有接（返回 null），走现有 SDR 路径；上游的 `hdr_master.cpp` 与 `masterColorSetHdrFrame` 那套没有移植。
- 设置端（`LeicaStyle` / `LeicaM10rStyle` / `LeicaM240Style`）本来就是合并保留的上游版本，3.5.0 补上了对应的原生实现；M240 的 `smooth` 模式此前在 payload 里对不上文件（是 `natural`），这一步一并修正。

实测（PKJ110，3.5.0 之前各阶段均已验证）：三个风格预览表正常烘焙、日志零回退、`tone env f … -> true` / `O=true`；
M240 标准 / 鲜艳 / 平滑饱和度 0.427 / 0.610 / 0.515，M9 彩色 0.459、黑白 0.034。

### wb=2（M9/M240 固件 AWB）为什么还不对：窗口几何不匹配（2026-12-08）

阶段 3 的机制全部打通（采样 → 解算 → `awb_x`/`awb_y` 进 key），但套上解出的点之后预览偏冷偏青（截图实测中段
R 0.432 / G 0.521 / B 0.552，用户描述为银白色光），而且解出的点在静止画面上还会漂（236,190 → 258,219 → 324,305）。

逐项排除后定位到**空间几何**：

| 排查项 | 结论 |
|---|---|
| 引擎解码是否自洽 | 是。`sceneGreyLuminance` 在 Preview 与 Main 两条路径给出**完全相同**的 Y（0.01692），`greyCode=0.36130`、`cap=0.77607`；`scale = 0.18/greyY` 是引擎本来的归一方式（帧的灰不一定是 0.18），不是 bug |
| 采样码与屏幕值是否同一空间 | 不是。采样到的 LMT 输入码均值 0.515/0.503/0.521，而屏幕（不套点）实测 0.771/0.793/0.794 —— 预览流不是显示参考的，这本身正常 |
| 采样窗口是否描述了画面 | **不是**。把 M9 的 29×19 窗口打成粗略亮度图，与屏幕同一区域对比，两张图不相关：采样图右半是暗的、亮区在左上；屏幕右上亮、下半整体亮 |
| 采样 pass 是否污染画面 | 不是。`leica_preview_gl.cpp` 绑自己的 FBO，结束后恢复原 draw/read framebuffer 与视口 |

原因：M9 的窗口格按 **M9 固件帧 2608×1736** 的归一化坐标取样（`leicaTap` 里写死的 `2608.0` / `1736.0` 与列偏移 -15/-16），
而本机预览的源纹理是另一套画幅/裁切（很可能带 EIS 裁切或不同宽高比），窗口因此落在错误的画面区域 —— AWB 看到的是
别的场景内容，既算错又随画面变化而漂。

因此 `persist.omnicam.leicaawb` 默认保持 0（wb=2 在预览里退回帧自身白点，稳定）；置 1 可打开做实验。成片侧
（`leica_capture` 的 ProProc 窗口采样）仍未接。

要做成 wb=2，下一步是**标定本机预览源纹理的几何**：加一个诊断 pass 模式（`uLeicaSample = 9`）在源纹理上取一张均匀网格，
与屏幕同一区域对比，确定是否需要翻转/旋转/缩放，再把 M9/M240 的窗口格坐标按标定结果换算。这一步不涉及引擎格式，
风险低于 format 4→6 的迁移。

### 环境故障：LSPosed 不调用 native_init，整个原生层静默失效（2026-12-08）

症状：预览一切正常（Java 钩子驱动），但**成片侧完全没有反应** —— 没有 `capture camera=` 日志、`live/` 里只有 `p*` 预览目录、
没有 `mb*` 成片目录，也没有任何 `FilmProProc` / `GRBasicTone` / `LeicaCapture` 原生日志。相机不崩、不卡，只是所有成片功能
（成片 LUT、胶片颗粒、柔光、LUT 槽、GR 调色盘、自然 LCE、Leica AWB 窗口）都退回原厂管线。

识别方法（一条就够）：

```
adb logcat -d | grep NativeEntry
```

`native_init` 开头会打 `native_init called in [<进程名>] entries=…`。**没有这一行 = 原生层没启动。**
（库本身是加载了的：JNI 函数照常可用，所以预览烘焙、`preview solve` 这些都还在工作 —— 这正是它容易被误判成「某个功能坏了」的原因。）

已排除的原因（2026-12-08 实测）：

- 相机应用没有更新（7.006.352，11-26 安装）；系统版本未变
- `persist.omnicam.nativeoff` 为空
- APK 里 `assets/native_init`（`libjiege_native.so`）与 `assets/xposed_init` 都在
- 模块自己的进程里 `native_init` 同样没被调用 → 不是相机进程的作用域问题
- 软重启 zygote（`setprop ctl.restart zygote`）无效；正常（非降级）安装新版本号无效
- 没有崩溃（`Crash due to signal` 那条来自别处，栈里没有本模块的库）

判断：LSPosed 的原生模块注册在模块 APK 被反复替换（含 `-d` 降级安装）之后没有刷新。这类注册通常在**硬重启**时重建；
本机是临时 root、不能硬重启，所以暂时只能等能重启时恢复。恢复后应先确认 `NativeEntry` 那一行出现，再验证成片功能。

期间代码侧的加固（已合入，见 `native_entry.cpp`）：`sweepLoaded()` 增加了 `libAlgoInterface.so` /
`libBasicTonePhoto.so` 并分发 `onLibraryLoadedForGr`；`native_init` 增加一次延迟清扫，避免「注册得晚 + 之后没有库加载事件」
时成片钩子永远装不上。

### 重启后 M9 预览变灰：Leica AWB 表被旧模块的 service.sh 丢掉了（2026-12-08）

现象：硬重启 + 重新 root 之后，大师模式下 **只有 Leica M9 变灰**，M240 / M10-R 正常；判据 `tone env f … -> false`、`O=false`。
（重启前原生层是死的，看不出来；原生层恢复后才暴露。）

原因：相机引擎目录 `files/jiege/mastercolor` 里三张 Leica AWB 表不见了 ——
`m9_awb_p3.bin`、`m240_awb.bin`、`m10r_awb.bin` 全部缺失（`hncs_engine.bin` / `scene.bin` / `fotufilm.bin` / `looks/` 都在，md5 与仓库一致）。

`service.sh` 开机时按 `module.prop` 的 versionCode 与 payload 比对引擎目录，不一致就 `rm -rf` 重铺。
**仓库里的 service.sh 会铺这三张表**（`cp` + `cmp` 都有），但设备上装的是 **3.1.91 / 617 的旧模块**，旧 service.sh 不认识这些文件，
重铺时就没有它们。M9 的 `m9Data()` 加载 AWB 表失败 → 烘不出表 → 灰；M240 / M10-R 在当前 wb 模式下用不到表，所以不灰。

识别方法：

```
ls -l /data/user/0/com.oplus.camera/files/jiege/mastercolor/*.bin
```

没有 `m9_awb_p3.bin` / `m240_awb.bin` / `m10r_awb.bin` 就是它。

处理：把三张表铺回引擎目录即可（`cp` 到 `files/jiege/mastercolor/`，`chown` 成相机的 uid）。
**要根治必须刷带新 service.sh 的模块包**（3.5.1 起），否则下次重启还会丢。

排查过程中确认无关的因素（都实测过）：`persist.omnicam.palettepath`（0 / 2 都试过）、`nativeoff=lutslots` / `=all`、
payload 的 basictone（`SimTool_Preview_Palette_Normal.ini` 等都在）、引擎三件套（md5 与仓库一致）、
以及预览着色器注入（默认未注入）。灰屏期间 `MasterColor` 的预览表其实一直在正常烘焙（`preview table` / `preview LMT` / `preview reload`），
`MasterPalette` 的 `tone env f` 返回 false 是结果不是原因。

### LSPosed 不调用 native_init（2026-12-08，已恢复）

硬重启前，模块的 `native_init` 在任何进程都没被调用：预览（Java 钩子）正常，但成片侧全部原生功能静默失效。
**硬重启 + 重新 root 之后恢复**（logcat 出现 `NativeEntry: native_init in the camera process`）。
识别方法：`adb logcat -d | grep NativeEntry`，没有 `native_init called in [...]` 就是原生层没启动。
期间为绕过它而加的 `sweepLoaded()` 扩展与延迟清扫线程已撤回（见提交记录）。

### M9 固件 AWB 在这台机器上偏暖：块超出了固件的电平有效窗口（2026-12-08）

成片侧 wb=2 打通之后（见上一节），M9 的「M9 测定」成片偏冷/银白，而 M240 / M10-R 的测定正常，
M9 的「手机测定」(wb=0) 和「预设白平衡」(wb=1) 也正常。原因：

**只有 M9 的固件 AWB 有硬性的电平有效窗口。** `M9Awb::run()` 用 14-bit 码判定每个块是否有效：

```cpp
const double loThr = (iso <= 0 || iso <= 640) ? 100 : (iso <= 1600 ? 300 : 500);
valid[i] = mn > loThr && mx <= 13499;      // 白电平 16383
if (nValid < 10) { ... 放宽到 mn > 1 && mx < 16300 ... }
```

实测（PKJ110）：

```
m9Auto blocks used=551 min=30 max=69173 meanMax=5894 over13499=54 under100=19 k=0.6598 bv=1500
```

最亮的块到了 **69173**，是白电平 16383 的 4 倍多，54 个块超过固件上限 13499 —— 固件把超限的块判无效
（有效块不足时还会走放宽分支），估计因此被带偏：解出 3283K，而帧自身是 4323K。
M240 / M10-R 的 `m240Auto` / `m10rAuto` 没有这套窗口，所以同样的窗口数据它们没问题。

wb=0 与 wb=1 不受影响，因为它们**不用窗口统计**：wb=0 用帧自身白点，wb=1 直接取 M9 固件的预设平面点
（`m9Preset` → `awb.preset()` + `awb.gainAt()`）；只有 wb=2 会跑 `m9Auto`（窗口 → dual-DCP 桥 → 固件 AWB）。

缩放的来源：`leicaCaptureFrame` 里 `toScene = ispGain * 0.18 / greyY`（这台机器 greyY = 0.01692，toScene ≈ 10.67），
再乘 `k = leicaExposure(key, kM9BaselineEv)`（实测 0.6598，EV≈0）。两者相乘把传感器削顶映射到 M9 白电平的 ~7 倍。
`greyY` 是引擎在 **LMT 输入域**的灰（经过 CCM / AWB 与编码），而窗口是**源域**的，两者的比例被上游当作近似相等 ——
在这台机器上这个近似差了一个量级。要彻底修需要确定源域的正确灰，属于后续工作。

**当前处理（已合入）：偏离保护。** `solve()` 里 M9 解出的色温与帧自身色温相差超过 `kMaxAwbDeviation`（800K）时，
改用帧自身白点对应的平面点（`leicawb::m9Camera`），M9 管线照常跑、白平衡用手机的：

```
M9 AWB 3283K is 1040K from the frame's 4323K: using the frame's white (plane 306,228)
```

实测成片不再出现银白色（用户确认两张都正常）。

### X8U 的 ProProc 内核是 30 个参数（2026-12-08）

上游的成片窗口采样按 43 个参数的 ProProc 内核写死（`args[28]` = dst、`args[29]` = 首行、`args[30]` = 高度、
`args[24..27]` = 缩放与偏移），而 X8U 提交的是 `proproc_rgb_p010_u16_c1_buf`，**只有 30 个参数**，
所以 `leicaCaptureProProc` 与胶片颗粒的 `filmProProcRun` 在这台机器上一直直接跳过。

实测两套布局的头部索引相同（src 与几何 0..3、CCM 缓冲 17、红蓝增益 12/13、ISP 增益 15、lux 16、maxValue 20），
只有尾部不同：dst / 首行 / 高度在上游是 28/29/30，这里是 **27/28/2**；上游的缩放与偏移参数在这里没有对应项，
X8U 的输出覆盖整个源，所以显式传 1/1/0/0。

`ccm_dump.cpp` 里 `leicaCaptureProProc` 原来只在 `filmProProcOwns(name)` 为真时被调用，而它只认 `proproc3F_` 前缀；
现在任何 `proproc*` 提交都会调用它（它自己有参数个数守卫）。胶片颗粒那条路仍然只认 43 参数，**没有动**。

### 预览侧固件 AWB（wb = 2）：采样器读的是正确的全画幅帧，剩下的是 M9 估计的抖动（2026-12-08）

之前判断「预览采样器读到的是另一个流」是**错的**。用成片做参照重新比对：

| 对比 | 相关系数 |
|---|---|
| 预览标定网格 vs **全画幅成片**（同方向） | **r = +0.793** |
| 预览标定网格 vs 屏幕取景器 | r = +0.177（最佳裁剪 0.446） |

预览采样器读到的就是正确的全画幅传感器帧；不一致的是**屏幕** —— 屏幕 9:19.5，取景器显示的是帧的裁切/缩放，
之前拿屏幕当参照，方向就错了。M9 固件 AWB 的晶格本来就定义在全画幅上，所以几何没有问题。

两个真问题：

1. **着色器注入的门控时机**。注入是按 `armed()`（运行时 arm 状态）门控的，而着色器源码是在相机加载时打补丁的：
   相机以普通模式启动时 `armed()` 为 false → 着色器没有 `uLeicaSample` → 之后切到大师再 arm 也找不到这个 uniform
   （日志：`program 30 has no uLeicaSample`）。改成按两个 opt-in 开关门控（`injectWanted()`，打补丁时就能确定），
   开关在补丁之后打开需要重启相机。
2. **M9 在预览窗口上的估计非常不稳定**，帧与帧之间在 3662K–4890K 之间跳（成片侧同样的解算只有 3227–3452K）。
   预览因此在「保护后的点」和「M9 自己的点」之间来回切 → 取景器在正常与银白之间闪。
   处理：连续 3 次解算一致（±8 个平面单位）才采用一个点；已经写过点后，新点要差超过 25 个单位才替换。
   不稳定时预览保持帧自身白点。实测闪烁消失（用户确认）。

偏离保护（`kMaxAwbDeviation` = 800K，在 `solve()` 里）对预览路径同样生效。

现状：`persist.omnicam.leicaawb` 默认仍是 0 —— 打开后预览只会在这台机器上偶尔采用 M9 的点（它太抖），
却要付出着色器注入和每 200 ms 一次 GL 采样的代价，所以保持 opt-in。
GR 参数盘：饱和度行确实调的是饱和度（附实测），并让色阶不再逐通道截断

有网友反馈 GR 的「饱和度」行调出来像冷暖。用属性驱动（persist.omnicam.grsat / grhue，GrToneParams 自带的免 UI
测量通道）+ 取景器截图做了三组实测（PKJ110，GR 模式）：

| 行 | 0 | +40 | −40 |
|---|---|---|---|
| 饱和度（平均色度） | 0.510 | **0.684（+34%）** | **0.132（−74%）** |
| 色相（色度 / B-G） | 0.514 / −0.067 | 0.511 / **+0.000** | 0.512 / −0.062 |

- 饱和度行大幅改变色度，−40 时画面接近灰 —— 是饱和度，不是冷暖
- 色相行在色度基本不变的情况下把 B-G 从 −0.067 推到 0.000 —— 是色相旋转
- **相机的原生行几乎是惰性的**：把模块自己的色阶关掉（persist.omnicam.grsatoff=1）后，同一行 ±40 只让色度变化
  +0.9% / −3.6%，与代码注释一致（GR 的 Sat 轴只推动 SC 表，引擎把它当亮度曲线读）

网友的感觉有来源：+40 时 R-G 涨 94% 而 B-G 只涨 41%，这个不对称读起来像暖偏。原因是色阶施加在相机的 LUT 链内部
（gamma 编码域），之后还要经过它的 tone mapping / CWCM，蓝色先被压缩。

本次改动：色阶不再逐通道截断 —— 任一通道要越界时按同一系数衰减整个 delta（master_lut_slots.cpp 的
grSaturationStage 与 MasterLutSlots.saturate 各一处）。逐通道截断会让一个通道停在轨上、其余继续走，那本身就会偏色。
实测表明这个改动对常见画面几乎无影响（大部分表项不触界），所以它不是上面那个不对称的原因，只是把算子改正确。

另加测量开关 persist.omnicam.grsatoff=1：保留挂钩与属性驱动、只跳过模块自己的色阶，用来单独测相机原本的行为。
GR 饱和度改到输出侧（相机色彩链之后）

有网友反馈 GR 的「饱和度」行像在调冷暖。实测确认那一行确实是饱和度（−40 时平均色度 0.51 → 0.13），但 +40 时
R-G 涨得比 B-G 多，读起来像暖偏 —— 原因是色阶施加在**合成 3D LUT**（相机 tone mapping 与色域 LUT 的输入）上。

本次把预览的饱和度改到**输出侧**：在预览着色器里，紧跟 3D LUT 采样那一行之后插入 `applyGrSat()`，
此后只剩「只改 Y」的暗角与可选的缓存灰度，不会再有曲线扭曲它。

实现要点（都已验证）：
- MasterPhysicalVignette 的着色器注入新增 `uniform float uGrSat` 与 `applyGrSat()`（围绕 luma 缩放色度，
  任一通道要越界时按同一系数衰减整个 delta）
- 注入点是 `vFragColor.rgb = texture(uLut3dTexture, vFragColor.rgb).rgb;` 之后 —— 这台机器的预览着色器
  **不调用 apply3DLut**（内联采样 uLut3dTexture），所以早先按 apply3DLut 赋值匹配的写法一个都没命中；
  两种方言（vFragColor / FragColor）都保留在回退列表里
- 饱和度值来自 MasterLutSlots.grSaturationAmount()（行值 -40..40 → -1..1），仅在 GR 模式生效
- 输入侧的表格色阶默认关闭，可用 persist.omnicam.grsatgl=0 回到旧路径做对比

实测（PKJ110，671）：注入日志 `GR saturation after the LUT sample, resId=…026/…027`；
三档测量色度 0.538 → 0.693（+40）/ 0.158（−40），说明阶段生效。
把 0 档的像素代入公式，预测与实测在中亮段吻合（G 0.3994 vs 0.3973，R 0.630 vs 0.641）。

仍有待确认：按色相角统计，+40 时色相从 −61° 移到 −49°（约 12°），偏差集中在 B 通道（实测 0.243 / 预测 0.215）。
截图测量本身有分带选择偏差与屏幕合成噪声，无法据此断定色偏是否彻底消失，需要肉眼对比 grsatgl=1 / 0 两种模式。
GR 饱和度的成片侧：像素路线已被证伪，留待预补偿

想把成片侧的 GR 饱和度也搬到「输出侧」，实测证明**从 processCore 改像素这条路走不通**。

探测（只读）：`processCore(object, input, output, parameters, metadata)` 拿到的 Image 结构是
`ints 4096 3072 2 12582912 37748736 1`（宽、高、?、w*h、3*w*h、?）+ 四个指针字段，即**8-bit 平面 RGB，
三个通道各一块**。但偏移 0 的指针是 `0xc0000001000`，而该进程的 `/proc/self/maps` 里**没有任何映射包含它**
（地址空间最高只到 0x768c…）—— 那是 GPU/驱动的虚拟地址，CPU 不可写。

因此写了一个带三重守卫的像素阶段（开关默认关 `persist.omnicam.grpx`、只处理 width>=3000 的帧、
写入前用 /proc/self/maps 校验整段可写）。守卫按设计拦下了：

```
E GrCaptureStage: skipped: 4096x3072 planes not writable at 0xc0000001000
```

没有崩溃、没有损坏成片，同时把这条路线证伪了。代码保留在 gr_basictone.cpp 里作为记录，默认不启用。

成片侧的现状与下一步：饱和度仍在合成 LUT（相机色彩矩阵之前）上做，+40 实测色度 ×1.36、色相有可见偏移。
要让它色相中性，正确做法不是改像素，而是**预补偿**：饱和度算子在输出空间是线性的 3×3（围绕亮度缩放色度），
若相机该帧的颜色矩阵为 M，则在 LUT 输入侧施加 T = M⁻¹ · S · M 即可得到与输出侧完全等价的结果。
M 可以像 Leica 那条路一样从 ProProc 的 ccmTable（args[17]）读到。

## 3.6.0 稳定版：泄漏与卡顿审计

审计方式：按模式全仓检索 + 逐项读实现 + 设备实测（日志增长率、判据、崩溃与 ANR）。
实测结论：**模块日志增长率从 1721 字节/15 秒降到 0**（同一场景、同一取景器状态）。

### 修复

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 1 | `PopSoftFocusTemperature` 的 `FilterIpuAdapter.drawFrame` 钩子 | 去重键里含**每帧都在变**的色温，所以"变化才打日志"实际是**每帧**拼 6 段字符串 + 写一行日志，在绘制线程上；一个会话的模块日志能到 2.7 MB | 去重改用廉价数字签名（只含流派/强度/增益/模式），签名变化时才拼字符串 |
| 2 | `GrParamDock.sync()`（350 ms 一次）、`GrScaleBar.look()`（600 ms 一次） | 每趟都调 `Resources.getIdentifier(name,"id",pkg)` 做资源名查找，主线程、进程存活期间一直跑 | 资源 id 每进程解析一次并缓存 |
| 3 | `leica_preview_gl.cpp` 的 `targets` | 按 EGL 上下文索引的 `Target`（FBO + 纹理 + 2 个 PBO）只增不删，切换模式/重建 surface 就多一份，永不回收 | 记录插入顺序，超过 8 个就丢弃最旧的条目 |
| 4 | `leica_capture.cpp` / `film_proproc.cpp` 的 `programs` | 同样按 CL 上下文索引，只增不删（每个含若干 kernel/program） | 上限 4；丢弃时**不销毁对象**（对已销毁上下文调 clRelease 是未定义行为），只清账，宁可留几 KB 也不冒崩溃风险 |
| 5 | `LeicaAwbSampler.onShaderUse` | 每次着色器绑定都 `glGetUniformLocation("uLeicaSample")` 做驱动名字查找（等于每帧一次） | 按 program 缓存位置 |
| 6 | `MasterPalette` 心跳、`TiltShiftCapture` 的 "use case kept" | 每 6 秒一条心跳；"use case kept" 同值反复打 | 心跳改每 500 tick（约 60 秒）；后者只在值变化时打 |

### 安装可靠性（"装好即用"）

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 7 | `service.sh` 的 master colour 铺装 | 铺装失败**也会写 stamp**，之后不再重试 —— 引擎目录半残缺会永久失效，直到重新刷包 | 只有 6 个文件齐全、`looks/` 存在、`hncs_engine.bin` 的 magic 为 `HNCSENG1` 时才写 stamp；否则删掉 stamp 让下次启动重试 |
| 8 | `MasterPalette.palettePath()` 的默认值 | 默认 `2`（装调色盘 gate），而更新时 `uninstall.sh` 会删掉全部 `persist.omnicam.*`，于是更新后回到 2；PKJ110 上验证过的是 `0` | PKJ110 默认 `0`，其它机型仍为 `2` |

### 审计后确认无问题的项（未改动）

- 静态持有 Activity/View/Dialog 的类（`HighPixelFilterRow`、`GrParamDock`、`GrPanel`、`MasterProPresets`）都有清理路径（`hide()` / `remove()` / `release()`），且 tick 链在 `stopped` 时不再自续
- `live/` 目录有清理：超过 192 MB 按批删除，保留最近 8 个
- `handled` 集合（自然柔化 / 移轴）上限 32；`FillLightSave.requested` 5 分钟过期；`sceneOfFrames` 上限 12；`passes` 有上限
- 卸载脚本：更新与真删除用「更新标记 + 15 分钟新鲜度」区分，真删除走 `uninstall_full.sh`，缺文件时有降级兜底
- 全部模块脚本（7 个）在设备 `sh -n` 下语法通过；`zip_module.py` 已排除 `.idsig`/`.zip`/其它 APK，并给 `.sh` 写 0755

### 顺带说明

GR 的「饱和度」行在成片侧仍在合成 LUT 上（详见上一节：像素路线证伪、预补偿缺数据源）。预览侧已是输出侧。
