# Find X8 Ultra（PKJ110）适配

> **⚠️ 测试机是临时 root，禁止硬重启。** `adb reboot` / 关机再开机 / 长按电源重启都会掉 root，KernelSU 不再启动，`post-fs-data.sh` 不执行，本模块的全部绑定（含 `filters_lut` 四个 HLG 表）失效，`su` 也一起没了。需要重启只能用软重启，例如 `su -c 'stop; start'`。掉 root 后只能手动重跑临时 root 流程恢复。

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

现在这三个库都在 `payload/lib64/`，`post-mount.sh` 按 profile 逐个绑：PMA110 绑路由库和两个后端，PKJ110 默认一个都不绑（保持原厂 BasicTone），`persist.omnicam.palettebt=1` 时才把 X10 后端绑到原厂名。

`libBasicTonePhotoX9/X10.so` 这两个名字原厂没有，靠 `system/` 覆盖落下去其实不会顶替原厂库，所以严格说留在 `system/` 也算安全。搬走是为了同一个理由不留例外：`system/` 覆盖没有设备分流的机会，X8U 上 `/odm/lib64` 平白多出两个 X9 后端只会让排障时看错（`Diagnostics` 正是遍历这个目录）；而且 Hybrid Mount 的目录布局和 mountify 的上移行为都要额外兼容。现在 `module/system/` 已不存在。

X8U 默认用原厂 BasicTone（大师色彩能出片，相册调色盘没有后端）。要换成调色盘优先：

```sh
setprop persist.omnicam.palettebt 1   # 重启相机；属性名必须 ≤31 字符（PROP_NAME_MAX）
```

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
| 大师 LUT 槽 / 对比度 / 颗粒 | **不提供** | 槽挂在 X9 后端的类布局上（`+0xd48` / `+0xd50` / `+0xd58`），X8U 用原厂后端，写错布局会改坏表；Java 与 native 两侧都按设备跳过 |
| 物理柔光 | **待实机确认** | Muse 在 X8U 上走 `MsRenderHDRHostBuffer`（`SMsHostBufferInfo`）；`SMsEffectParam` 的 +0x48/+0x4c 两版一致 |
| 哈苏超清模式 + 滤镜/调色盘 | 可用 | `HighPixelSupport` 答 `com.oplus.camera.hasselblad.super.definition.support=true` 把入口放出来（X8U 原厂是 false），`HighPixelEffects` / `PaletteFeatureSwitch` 补滤镜行与调色盘；实机模式栏出现「哈苏超清」并显示 5000 万像素 |
| 放宽 25MP | 可用 | 只放决策树副本（两份 HybridRaw 计划去掉 ISO/温控/运动/连拍否决） |
| 哈苏超清 200MP 门禁 | **不提供** | X8U 没有 200MP 读出；设置页已隐藏，`service.sh` 不投放 |
| 移轴模式 | **不提供** | 需要 `camera_unit_config` / feature protobuf 的 `tilt_shift_mode` 行与决策节点，X8U 那套配置来自 Muse（不含移轴） |
| 专业视频 OpenGate | 可用 | `OpenGateX8u`：`q9.g.p()` 恒答真让入口进配置，`getSupportedList` 在分辨率行末尾补 `video_size_open_gate`；实测 3072x4096，与 Log 可共存 |
| 专业视频 Log LUT | 可用（含直出烧录） | `LogLut` / `LogLutDirect`（r580 版）：LUT 药丸、面板、自定义 cube 导入都在；直出开 → LUT 合进成片，直出关 → 平灰 Log，4K 与片门全开都一样。见下节 |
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
7. 想试调色盘成片：`setprop persist.omnicam.palettebt 1`，重启相机，对比大师成片是否还保留 look。
