# 模块机制

Find X9 Ultra（PMA110，相机 7.006.103）上各项功能的原理与涉及文件。配置类改动在 `module/`，钩子在 `app/src/main/java/local/jiege/hook/`。设备排查方法见 [DEV_NOTES.md](DEV_NOTES.md)。

## 相册调色盘

相册（17.10.7）的“色彩风格”页（风格列表、调色盘面板、按照片 `filter.info` 还原相机的滤镜与调色盘）有三处：

1. 开关 `feature_is_support_color_palette` 要求 `ro.product.first_api_level >= 37`，本机是 36，其余条件（相机 `com.oplus.feature.color.palette.support`、IPU 调色盘、Find 系列、工程保存）都满足。钩子 `palette/GalleryColorPalette` 只把这一个开关答为真。
2. 调色盘模式经 `CombineLutProcessUnitSDK`、`PaletteColorTable` 出图，系统的 `com.oplus.camera.unit.sdk.jar` 自带这两个类；`GalleryColorPalette.hookSdkLoader` 把钩子挂在相册加载的这个共享库加载器上，不替换加载器。
3. 出图路径：相册给 SDK 的是 GL 纹理，SDK 走系统 APS 的纹理入口（`input_texture`／`output_texture`），引擎经 `libBasicTonePhoto.so` 路由到 X10 后端（相册传 CamMode 6）。路由库源码是 `tools/basictone_router/router.c`：拍照（6）、人像（8）且请求带调色盘时走 `libBasicTonePhotoX10.so`（Find X10 原库），其余走 `libBasicTonePhotoX9.so`（本机原库）。调色表来自 `payload/x10_basictone/palette`。
4. 大师成片的调色盘：大师成片的 `filter.info` 为版本 4，`capture.mode` 为 master。`palette/GalleryPaletteScope` 让大师成片、调色盘拍摄的照片和无 `filter.info` 的图进入调色盘模式；影调、饱和度、柔光没动时用相册自己的直通（`shouldPassThroughAsOriginal`），阶段不运行，主图只经滤镜阶段。阶段运行时，引擎在 `is_hdr` 下按照片的 `hdr.transform.data` 重建 HDR 再调色，而大师成片里这份数据是相机在成片最后一步已经做过的大师 HDR 变换，再用一次等于叠第二遍影调；`palette/GalleryColorPalette` 对大师成片把该数据置空，引擎按 SDR 编辑只处理基图，增益图由相册原样带过，成片仍是 UltraHDR。其他拍摄的照片保持原行为，相机的其他滤镜照片仍用原厂滤镜编辑器。
5. 滤镜识别：相机在大师成片的 `filter.info`（偏移 28，最长 100 字节）里记应用侧的类型（`800t.bin`、`positive_normal.bin`），相册大师组里列的是大师文件（`800t_master.bin`、`positive_master.bin`），按名字找不到就丢滤镜。`GalleryPaletteScope` 钩 `FileExtendedContainer.getExtensionData("filter.info")`，对 `capture.mode` 为 master 的照片，把去掉 `_normal`／`_sdr`／`_hdr` 变体后加 `_master.bin` 的名字回给相册，只在大师组里确有同名项时才改（组内容由 `GalleryFilters` 在 SDK 初始化后记下）。
6. 模块滤镜的调色盘：相册只对 SDK 颜色表（`PaletteColorTable.hasPalette`／`get`、`PaletteSeekbarColorTable.get`）里有的类型显示调色盘入口，这两张表是固定 Map，不含模块滤镜。`GalleryFilters` 钩这三个方法，对目录里的模块滤镜类型答“有”，并给表里 `default` 的行，面板和强度条可以绘制。

7. **GR 成片不进调色盘**（2026-12-07）：GR 走的是大师管线，`capture.mode` 也报 master，所以上面第 4 条把它一起收进了调色盘模式 —— 但 GR 模式本身没有调色盘，成片里也没有可还原的滑杆记录。GR 会把 `gr.effect.info` 写进照片（`post-fs-data.sh` 就是靠它装 GR 水印），`GalleryPaletteScope` 现在先读这个块，读到就只给滤镜模式，不再提供调色盘。

已知限制（**固件自带的，模块改不了**）：**在“风格”里切过任意滤镜之后再划动调色盘，画面会先彩屏（整块颜色错位）再黑屏**。2026-12-07 用 `persist.omnicam.palettestock=1` 把模块在这条链上的四个钩子（输入替换、BasicTone 阶段、输出写入、几何对齐）全部退化成「模块不存在」后仍复现；把整个模块关掉时调色盘根本不出现（特性开关是模块打开的），所以那条对照无法用「关模块」来做。同一个属性下“只切滤镜、不划调色盘”一直正常。结论：问题在相册 SDK 的滤镜阶段与调色盘阶段叠加，不在模块这四条钩子里。

3.4.1 起把上游那套原生大师色彩/柔光/风格退回合并前（见 [X8U.md](X8U.md) 末节）之后，同一个动作的表现变成「**不再黑屏，但画面会定住**」——比黑屏好一档，仍然是同一条 SDK 路径。想让入口在切滤镜后自动收起做不到：可见性走 `ColorPaletteMode.lazy` 的 `getValue` 代理，SDK 每次会话只读一次，`GalleryPaletteScope.foreignFilter` 标记因此只能在会话内起作用（代码保留，等哪天 SDK 改成按帧读）。

### 结论：相册调色盘只能用系统 SDK（2026-12-07 定案）

二分到最后一层的结果（同一张大师照片、同一套滑杆）：

| 形态 | 结果 |
|---|---|
| **系统 SDK + 模块只回答特性开关** | **标准滤镜与其它滤镜划动都正常** |
| 系统 SDK + 旧的六个钩子（Opus 原来的做法） | 切滤镜后画面定住 / 黑屏 |
| 铺入 SDK（自己建 loader，Muse 的做法）+ 钩子全关 | 仍然偏红 |
| 铺入 SDK + 钩子全开 | 偏红，模块滤镜上时有时无 |

也就是说：**这台固件的相册调色盘只接受「什么都不改」**。模块能做的只有把 `feature_is_support_color_palette` 打开（这台机器 `first_api_level` 是 36，原厂答 false），以及让模块滤镜出现在列表里 —— 后者本来就已在列表中（`gallery MASTER catalog: … already listed 34`），所以不需要再注入。

现在的默认（`GalleryColorPalette.installGallery`）：
- 不替换 SDK loader，不装 `p010PathOnly` / `restyleDirectly` / `swapSrcInput` / `rotateSrcImageBlock` / `rotateSidewaysSrcDecode` / `alignPaletteOutputGeometry` / `swapOutputWrite` / `replacePassThrough`；
- 只回答特性开关，并在系统 SDK 的 loader 上装 `GalleryFilters`：模块滤镜进列表，并且**用 SDK 颜色表的 default 行提供调色盘** —— 在系统 SDK 上这一行就够用，模块滤镜的调色盘与原厂滤镜表现一致（2026-12-07 实测：入口有、颜色正常、来回切滤镜不黑不花）；
- 相机侧的调色盘（`MasterPalette` → `Lut3dDataManager`）不受影响，一直是正常的 —— 两条链本来就不同：相机是采集管线里的 LUT tone/sat，相册是 SDK + `com.oplus.aiunit.vision` 的选择性调色。

模块滤镜的调色盘可用 `persist.omnicam.modulepalette=0` 关掉（回到「只有原厂滤镜有调色盘」）。其余实验开关都保留，换一版固件时不用重编：
`persist.omnicam.palettesdk=1`（铺入 SDK）、`palettehooks=1`（那六个钩子）、`paletteegl=0`、`paletteswap=0`、`palettehdr=1`、`palettezero=1`、`modulepalette=1`。

相册进程需要看到 `/odm/lib64` 的叠加（`libAlgoInterface`、`libBasicTonePhoto` 的 X10 路由）。Hybrid Mount 把它创建的叠加登记到 KernelSU 的内核卸载名单，名单对档案里“卸载模块”未关的应用生效；档案只在 SukiSU 里改，`pm uninstall-system-updates` 会让 KernelSU 清除应用的档案（内核日志 `KernelSU: prune uid`）。所以 `post-mount.sh` 和 `service.sh` 用 `ksud umount remove /odm/lib64` 把这一项从名单去掉，相册和相机都不依赖档案；`/odm/etc` 下的配置绑定本来就不在名单里。其余叠加（`/system/etc`、`/product/overlay`、`/my_product/vendor`）和 4 个 ISP 绑定仍按原样卸载。`UnmountedGuard.filesMounted` 同时比对 `/odm/etc` 的配置绑定和 `/odm/lib64` 的库绑定，缺任一项时功能停用，诊断页标红。
相册的滤镜列表来自同一个 SDK 的 `FilterGroupManager`：`GalleryFilters` 在它初始化后把目录里默认开启的模块滤镜追加到普通组和大师组末尾（名称用目录标题，原厂序号不变）；导入滤镜在相机私有目录、相册读不到，不列出；LUT 不在 `/odm/etc/camera/meishe_lut`、`filters_lut` 的也不列出。

## 相册编辑理光水印

理光模式的照片尾部有 `gr.effect.info`（GRInfo，13 个 float），水印样式为 `gr_style_N`。相册编辑器只在照片解析出 GRInfo 且 `feature_is_camera_gr_supported` 为真时提供理光水印，而扩展信息解析（符号 `Extend.parse`）只在水印品牌含 realme（符号 `Brand.isRealme`）时读 GRInfo；本机照片的品牌是 OPPO。`GrGalleryWatermark` 在解析带 `gr.effect.info` 的照片期间让品牌判断返回真，其余照片不受影响。

水印状态由 `watermark/WatermarkCore` 决定分组，`WatermarkHooks` 接入相机的读写、模式切换、拍摄判断和编辑器返回。GR 照片固定独立；XPAN 由隔离设置决定独立或共享，其他拍照模式默认共享。`CameraWatermarkStore` 保存每组完整的样式、备用样式、开启状态和拍摄开关，关闭也是记忆值。GR 使用原厂限定模式槽，普通组与 XPAN 复用原厂照片槽；`WatermarkFiles` 保留其资源副本。相机设置页打开的编辑器记录发起组，Binder 和广播回传均写入该组；广播的异步资源拷贝完成后保留对应样式，并恢复当前组的资源。`WatermarkStyles.load` 保留原厂按拍摄 identity 存储的延迟处理 JSON，只为实时照片槽修正缓存样式。

理光水印开关为 `pref_watermark_gr_capture_switch_key`；拍摄判断期间的通用照片开关读取受 GR 开关约束。普通照片与 GR 写入按组分区，编辑器回传的另一侧空数据不能关闭该组；键删除也遵循同一归属。设置页的摘要读对应组的照片开关与样式。`GrWatermarkRenderer` 处理样式、字体和图标，`GrGalleryWatermark` 处理相册中的样式入口和素材。`GrModeHooks` 的模式进入调用 `BaseMode.onStart()`，保留理光水印状态。相机传给相册的空样式代表关闭，编辑页保留该空值。

## 大师水印的滤镜名

大师水印（`com.oplus.support.new.master.watermark`）的滤镜名来自预设记录的 `filterName`。`filters/FilterLabels` 按 `FilterCore` 的资源标题替换 `FilterNames.nameAt` 的结果，并通过 `Preset.filterName` 精确写入预设的滤镜名称字段；预设名称与参数键各自保留。模块 LUT 的原厂名称资源和捕获枚举映射独立于业务名称：部分 LUT 使用 Radiance 的注册资源与枚举，实际 LUT 文件仍由类型字符串指定。相册重建水印时，`watermark/WatermarkFilterNames` 优先使用照片 `master.mode.preset.info` 中的滤镜名称。理光风格的机型文字由 `ModelSpoof` 的 `MarketName.*` 适配负责。

## POP 成片的滑杆与 10X

POP 的光感、自然饱和度、色温、色调随拍照参数以 `KEY_MASTER_MODE_*` 送到引擎，成片要生效就必须经过 BasicTone。拍照链路里有四道门：

1. 初始化名单：SDK 把 `retro_camera_mode` 映射为 `common` 拍照配置，`oplus_camera_algo_switch_config` 里 `common` 的前后置项 `aps_algo_basic_tone` 都必须为 1，引擎才注册 BasicTone。
2. 决策规则：`SINGLE_ALGO_BASIC_TONE` 的条件要有 POP 分支（`REAR_NORMAL` 且 `retro_camera_mode`），另加前置 POP 分支（`FRONT_NORMAL` 且 `retro_camera_mode`，SDR 下前置靠它进入算法清单，其余模式要求 `ultra_hdr_enable`），并对其余使用 `common` 的后置三个模式、`AI_HIGH_PIXEL` 和前置 `FRONT_NORMAL/BOKEH/NIGHT` 加“非 POP”守卫，使它们保持原行为。文件：`payload/oplus_camera_preview_decision_config.json`（`post-fs-data.sh` 绑定到 `/odm`）与 `payload/unlock25mp/…` 同名文件（25MP 开关打开时读取）。
3. 流水线节点：`ApsCapDecisionRearNormal25021::addCommonPipelines` 与 `ApsCapDecisionFrontNormal25021::addCommonPipelines` 只在 `ultra_hdr_enable` 为真时加入 BasicTone 节点（算法 0x4e，三个节点）。
4. 全 0 跳过：BasicTone 预检在 POP 且四个值全 0 时直接返回；HybridRaw 交给它的是 10bit P010，跳过会把 P010 直接送去编码，主图损坏。

`libAlgoInterface.so`（`tools/patch_algo_interface.py` 生成）把第 3 处的两条分支（后置与前置 `addCommonPipelines` 里的 BasicTone 门）和第 4 处（`basicToneProcessV1` 的全 0 检查）改为 NOP，POP 走 SDR 时后置与前置的滑杆也生效。

10X 条纹：长焦（物理相机 4）硬件 IPE 离线处理在“10bit 输入 → 8bit 输出”时输出损坏，与 ISP 调校文件无关。让 IPE 保持 10bit 输出、由 BasicTone 转 8bit 即绕开。移轴不走这条路，见“移轴模式”。

## 调色盘：人像与前置成片

调色盘算法 `aps_algo_color_palette` 在后置人像、前置人像、前置拍照的算法清单里，但流水线没有节点去执行它。`libAlgoInterface.so` 在四个类（`RearNormal25021`、`RearBokeh25021`、`FrontBokeh25021`、`FrontNormal25021`）的 `addCommonPipelines` 入口跳转到代码段末尾空隙里的共用例程（`tools/algo/palette_nodes.S`，由 `tools/patch_algo_interface.py` 放入并扩展代码段长度）：

- 调色盘算法未启用：直接返回；
- Ultra HDR 开：把 `paletteInit/Proc/Uninit` 追加进流水线数组；
- Ultra HDR 关且没有滤镜算法：走库里原有的单节点 `0x458` 路径。

`paletteProc` 的依赖：后置人像 `bokeh3`；前置人像 `copyUhdrP010`；前置拍照 `fbHdrConvertUninit`（不能依赖 `copyUhdrP010`，会成环使 `endCapture` 中止）；`aps_algo_rsp` 启用时再加 `rspProcess`，并让 `rspUninit` 依赖 `paletteProc`，否则有人脸时 RSP 提前释放蒙版，相机在 `~ReSamPlingStrategy` abort。

## POP 0.6x 拍照

POP 在 0.6x 拍照会让 HAL（`vendor.qti.camera.provider-service`）在 `NodeBase::SetupRequestData` 的请求环缓冲里 abort。0.6x 的决策选 `ALGO_HR_REAR_UW0P6X-1X_50M`，需要 `rear_wide` 与 `rear_ultra_tele` 的 `surface_key_capture_full_size` 输出流，而 `camera_unit_config` 里 POP 的用例 `retro_camera_case` 的 `capture_raw10_fullsize` 只列了 `rear_main`、`rear_tele`。现已与 `sat_photo_full_size_case` 对齐（main、wide、tele、ultra_tele）。

## POP 鱼眼

鱼眼成片的圆球外是底座：`payload/meishe_lut/fisheyelayer.rgba.bin`（864×648 的 RGBA，黑底、中央透明圆孔，取自 ROM `PND110_17.0.1.202` 的 `/odm/etc/camera/meishe_lut/`，随 `meishe_lut` 合并目录挂到 `/odm/etc/camera/meishe_lut`）。`libAlgoInterface` 在 `retro_fish_eye_enable` 为真时给美摄设 `Fish Eye Enable` 与 `Fish Eye Layer File Path`，17.0.1.200 的 `libmsnativefilter.so` 原本不认路径，圆外是纯黑。

`payload/algo/libmsnativefilter.so` 是 17.0.1.200 的原库加 `tools/patch_msnativefilter.py` 的补丁，`post-mount.sh` 绑到 `/odm/lib64/libmsnativefilter.so`（标签 `same_process_hal_file`，与原库相同）。补丁动鱼眼、软焦与流光胶片（竖图、Ultra HDR 混合），其他模式与滤镜走原代码：

- **成片的两条路径**：基础、Inst、CCD 经 `MsRenderHardwareBuffer` → `CNvComputeRenderer` → `CompoundLut::RenderEffectYuvGps`，用一份 GL 文本着色器（`COMPOUND_YUV_FISHEYE` 变体）；预览、相机里的缩略图、流光走 18 份内嵌的 QSB 图形着色器。两处都换成 ROM 17.0.1.202 的鱼眼算法（`tools/algo/fisheye_glsl.py`、`fisheye_qsb.py`），并加了底座采样器（GL 绑定在纹理单元 13，QSB 在 12）。
- **底座纹理**：`hook_set_string` 记下 `Fish Eye Layer File Path`；`hook_bind_base`（QSB 路线）与 `hook_yuv_prep`、`hook_yuv_bind`、`hook_yuv_uniform`（GL 路线）按 `CNvFilterResourceManager` 缓存纹理，首次用 `UploadLayerTex` 上传，管理器销毁或释放资源时清掉。GL 路线里管理器在着色器绑定处已不在寄存器，纹理按线程（`tpidr_el0`）交接。状态放在 `.bss` 末尾新增的一页（`0x10a8800`）。
- **裁切**：新 ROM 的做法是“补边、画圆、裁边”：把 4:3 的输入原样画进短边放大 7/6 的帧（上下补黑边），圆内接于这个帧，再把黑边裁掉，所以圆的直径是画面短边的 7/6，两侧被裁。补丁在着色器里用坐标做同样的变换（`fyS`、`fyB`、`fyIn`），不经过拷贝。只对 4:3 画幅生效：其他画幅沿用 `RenderEffectYuvGps` 原有的“裁到 4:3、图形管线、拷回”路线，`GetCompundLutGraphicsPilelineUbo` 里的钩子（`hook_fish_flag`）读 `ParamSet` 的画幅串，非 4:3 时把写进 uniform 块的鱼眼开关从 1 改成 2，QSB 着色器据此不再补边。
- **清晰度**：`RenderEffectYuvGps` 开头会把输入先缩小再做鱼眼，补丁把系数改成与 ROM 17.0.1.202 一致：输出宽 ≥ 2600 取 0.85，更小不缩放（原值是 0.7 与 0.85）。
- **鱼眼参数**：手机的 `ParamSet` 没有焦距，着色器固定用后置超广角（0.6x）的取值：`scale` 0.6、各向异性 0.97、边缘镜像折返。

POP 的“去锐化”是美摄的软焦（`Soft Focus Enable` / `Radius` / `Thresh` / `Opacity`）。原库把软焦列为独立效果（id 9），与滤镜同时存在时成片走“拷贝、RGBA 效果链、再拷回”，CCD 会变色、INST 会丢鱼眼。`tools/algo/soft_focus.S` 按 ROM 17.0.1.202 的做法改成单趟：`DoProcessEffectsWithHarewareBuffer` 入口把“滤镜 id + 9”收成单个滤镜 id；CCD 与 Neutral CCD 在拷进 0.7 倍帧后原位模糊（`soft_blur_slot`）；Cinestill 800T、Portra 400、Polaroid 在软焦下改走复合渲染，复合渲染前先 `soft_process`（拷贝为 RGBA 再 `CNvSurfaceBlur::RenderEffect`）并以非 YUV 输入调用 `CNvCompoundLut::RenderEffectYuvGps`。只有软焦没有滤镜时仍走原来的单独模糊。Polaroid 的模糊参数不写采集标志（写了鱼眼画面会翻转）。预览走的 QSB 路径未改。

POP 的流光胶片（美摄 LightFlow）在成片着色器里按横向画布摆三团漏光，翻转标志 `flipLighX`、`flipLighY` 也是按横向定义的，输入是竖图时要靠 `LightFlow Input Vertical` 旋转 90°，但整套应用从不设置这个参数。Ultra HDR 下，`APSRefFrameProcessor` 因算法清单里有 `HDR_TRANSFORM`，让快速图先转成竖向（HybridRawLite 的 1280×960 变成 960×1280）再跑滤镜，成片仍在横向画布上滤镜后才转正，两者漏光相差 90°。`tools/algo/lightflow_vertical.S` 的三个钩子（`0x78d830`、`0x78d898`、`0x78daa4`，都在 `RenderEffectYuvGps` 的 uniform 上传里）在画布高大于宽时置竖向标志并互换两个翻转标志，漏光就落在与成片一致的位置。SDR 风格没有 `HDR_TRANSFORM`，快速图保持横向，不受影响。

成片着色器里流光的屏幕混合 `1 − (1 − 底图) × (1 − 漏光)` 只在底图不超过 1 时成立。Ultra HDR 的底图在高光处大于 1，`(1 − 底图)` 变负，漏光里大于 1 的通道（第三层红色乘了 2.2）会把该通道压到零，亮背景上就出现蓝青色。补丁在 `isSDR == 0` 时让这一步与同一份着色器里的贴图层混合一致：先 `toneMapFwd(…, 1/2.5, 0.75, true)`，混合后再 `toneMapBwd`；SDR 路径不变（`patch_yuv_gps_glsl`）。

不要对这个库下 uprobe：断点会让相机进程崩溃。

## 移轴模式

相机里完整的移轴模式出厂关闭，引擎算法 `aps_algo_tilt_shift`、GL 预览库和 `libCaptureBokeh.so` 的 `TiltShiftBokeh` 都在，缺的是配置，四层各需一处：

1. 特性标志 `com.oplus.feature.tilt.shift.photo.support`：HAL 侧写在 `payload/oplus_camera_config`（任何进程启动即可见），应用侧由 `service.sh` 写进相机 `override_config_data.xml`。
2. 模式列表数据库 `mode_data.db`：按特性标志建库，`service.sh` 开机检查库里有没有 `tiltShift` 行，没有就删库一次（`$MODDIR/tilt_db_reset` 标记保证一次）。不能靠抬高 `com.oplus.camera.mode.data.db.version`：HAL 里它是 Byte（最大 127），且重启后系统会在覆盖配置加载前先起相机进程，对 203 的库做“降级”重建。所以版本保持 102。
3. 镜头支持：`camera_unit_config` 把 `tilt_shift_mode`（操作模式 8001）加进五个后置镜头的 `mode_type_list`，并按 `photo_mode` 复制 `capture_stream_number`。
4. 界面特性：`camera_unit_feature_config.protobuf` 追加特性 `com.oplus.camera.feature.tilt.shift`，新增 `tilt_shift_mode` 条目（复制 `photo_mode`，`TiltShiftPhotoMode` 继承 `PhotoMode`），并在 `common` 与各后置镜头组追加该特性；前置不加。

成片模糊：拍照时引擎用预览决策算出的算法清单（`mApsAlgoFlags`），应用自己拼的清单只在没有决策结果时才用，而决策配置没有移轴节点，`aps_algo_tilt_shift` 永远进不了拍照清单（往决策 JSON 加节点无效，解析器跳过不认识的名字）。`hook/tilt/TiltShiftCapture` 钩 `ApsProcessor.createMetaItemInfo`，在 `mbTiltShiftOpen && mTiltShiftBlurValue > 0` 时把它插到 `aps_algo_rotate_mirror` 之前。

移轴成片是 SDR，走普通 MFNR（自带移轴的机型也是这样：移轴被排出 TurboHDR 与 HybridRaw，落到 ISP 渲染的 NV12 单帧链）。`tiltShiftProcess` 只接受 `NV21` 和 `YUV_420_888`，所以 `tiltShift` 不在 `capture.hdr.cap.mode.value` 名单里。HybridRaw 在 SDR 下交出的是面向 HDR 的 10-bit P010，而 SDR 路径没有 `hdr_transform` 把它转回 SDR，成片会偏亮；MFNR 没有这个中间量。

- 决策：入口 `PREREQUISITES_TILT_SHIFT_MFNR` 紧跟 `PREREQUISITES_PRIVACY_NOLINT`，条件为 `REAR_NORMAL` 且 `paramsHolder->tiltshift_open` 非 0，子链 `ALGO_MFNR`（NV12，算法清单空）。`SINGLE_ALGO_BASIC_TONE` 的移轴分支已去掉，移轴成片不过 BasicTone。四份决策配置（`payload`、`unlock25mp`、`face200m`、`face200m/unlock25mp`）都有，由 `tools/patch_tilt_mfnr.py` 写入。
- 用例：这台机器的相机配置对 8 位拍照选 `sat_photo_none_yuv_case`（`PhotoMode.getSurfaceUseCase`：设备配置 `KEY_QCOM_NONE_YUV_CASE_SUPPORT` 开且未开 10 位拍照时），它没有 `capture_yuv` 流，MFNR 的 NV12 请求在 HAL 里没有链接，`OemLayer::NodeBase::ForwardDeterminConfigInfo` 中止，`vendor.qti.camera.provider-service` 崩溃。`hook/tilt/TiltShiftCapture` 钩 `PhotoMode.getSurfaceUseCase`，只对 `TiltShiftPhotoMode` 把 `sat_photo_none_yuv_case` 与 `sat_photo_none_yuv_full_size_case` 换成 `sat_photo_case` 与 `sat_photo_full_size_case`（带 `capture_yuv`，与自带移轴的机型一致）。方法由 `PhotoMode` 声明，所以钩 `PhotoMode` 并按实例类型过滤。
- 决策文件的读取：开着「放宽 25MP」或「哈苏超清 200MP 解除人脸门禁」时，相机读的是 `files/jiege` 下的副本（`face200m.cpp` 重定向），不是 `/odm` 那份。

## POP 走 Ultra HDR 与前置 BasicTone

- 应用只对 `com.oplus.camera.capture.hdr.cap.mode.value` 名单里的模式发 `ULTRA_HDR_ENABLE=on`（`HdrAllRoutePresenter.B2` 优先读它）。`service.sh` 把 `retroCamera` 加进成片名单；预览名单 `preview.hdr.cap.mode.value` 不动。POP 成片因此带增益图（JPEG 里有 `hdrgm` 与 MPF 标记）。
- 前置 POP 滑杆：`common` 前置项（id 1）的 `aps_algo_basic_tone` 为 1；Ultra HDR 下前置流水线本来就加 BasicTone 节点，SDR 下靠上面第 3 处的前置 NOP。

## POP 的 SDR 风格

设置「POP 使用 SDR 风格」（`pop_sdr_style`，默认关）。成片是 SDR 还是 Ultra HDR 只取决于 `retroCamera` 在不在 `capture.hdr.cap.mode.value` 名单里；`hook/pop/PopSdrStyle` 钩 `CameraConfig.list`（`CameraConfig.u(String)`），开关打开时对该键返回去掉 `retroCamera` 的新列表（原列表是定长的）。名单在每次建会话时读取，切模式或切镜头后生效。模块侧的名单不变，SDR 路径需要的引擎补丁（上面的 NOP、决策里的 POP 分支）都已在。

## 前置 POP 拍完点缩略图闪退

Ultra HDR 拍摄后走“无缝 UI”路径：`PreviewRenderer.setSeamlessGaussianBlurBitmap` 在预览缩放状态下调 `BitmapUtil.cropCenterBitmapByScale`；缩放值小于 1（前置广角）时裁剪框大于位图，方法返回 null，调用方不检查就包成纹理，下一帧 GL 线程空指针，相机关闭。另外三处调用都判断了“缩放值 ≥ 1”。`hook/seamless/SeamlessBlurGuard` 在返回 null 时改返回原位图；目标方法由 `symbols.json` 的 `BitmapUtil.cropCenterByScale` 按错误日志字符串 `cropCenterBitmapByScale, error, sw: ` 定位。这是竞态，不是每次都崩。

## 注入状态与日志导出

PMA110 的 HDRTransform 输入虽然称为 P010，实拍转储中的 10 位值放在 uint16 的低位；离线读取不能直接套用标准 P010 的右移 6 位处理。

日志页的“成片转储”提供 RAW、ccmVec、HDRTransform 三个独立开关，默认关闭；更改后重启相机进程生效。文件保存在 `/sdcard/Android/data/com.oplus.camera/files/muse/dumps/`，按阶段与时间分目录，每组附带 `info.json`：`raw/` 保存 HybridRaw 的 PickFrame 读取的逐帧传感器缓冲及其打包格式、行跨度、黑电平；`ccm/` 在同帧输入上运行原厂 ProProc 的白平衡与 CCM 前缀，将 gamma 之前的 `ccmVec` 写为 RGB 交错、小端 float32，不改变原厂输出；`hdrtransform/` 保存大师主图和快图的输入 P010 与输出 NV21。读取 YUV 时按元数据中的行跨度、slice height 和有效宽高去掉对齐区域。三类全开时，5000 万像素拍摄一次约占 1.08 GB，并增加拍摄处理时间。

相机看不到设置应用（包可见性），所以由应用来问：`call(com.oplus.camera.entry, "jiege.diagnostics")` 落到相机导出的 `EntryProvider.call`，钩子（`hook/common/Diagnostics.java`）只对模块 uid 返回状态：符号解析数、缺失数、错误行数、进程启动时间、加载钩子的模块 APK、最近 600 行模块日志，以及相机的大师滤镜原厂列表（应用存进 `MasterFilterStore`）。调用会在相机未运行时拉起相机进程。`Log.e` 计入错误数。

主页状态（`ui/Diagnostics.kt`）：LSPosed（xposedsharedprefs 可用）、KSU 模块（`/odm/lib64/libAlgoInterface.so` 与 `/odm/lib64` 不在同一设备，即绑定挂载生效）、相机注入、符号匹配、功能加载。全部正常时状态卡为绿色；相机仍跑着旧模块 APK 时为橙色，提示重启相机；其余异常为红色。“重启相机”“重启相册”用 `su -c am force-stop` 后重新打开，没有 Root 授权时打开应用信息页。主页的“日志”是二级页：“开启日志”用 Root 起一个 logcat 写入应用缓存（两个 8 MiB 轮转文件），关闭时停止并保留；“导出日志”写一个 zip：概要、相机状态与日志、模块设置（授权码只标记已保存）、大师滤镜配置、应用自身 logcat，有 Root 时加 LSPosed 模块日志、logcat 与记录下的日志。

## 理光 GR 快门声

GR 模式向相机的播放器请求自己的音效（14 快门，15/16 长曝光开始/结束，raw `camera_gr_shutter*`），PMA110 的相机里这三个文件是 0 字节，加载永远不完成，请求一直挂在“加载完再播”的队列里。`hook/gr/GrShutterSound.java` 在 `SoundPool.load(Context, resId, …)` 遇到这三个空资源时，改为加载模块里 realme 相机（RMX5200 16.0.10.501，`com.oplus.camera` 6.070.215）的原版音效 `assets/gr_sounds/*.ogg`（首次复制到相机缓存）。相机的快门声设置、情景模式和本模块的快门声功能照常生效。

## 快启键指定模式

快启键以 `android.media.action.STILL_IMAGE_CAMERA`、`android_camera_launch_type=spruce_double_tap_launch_from_framework`（并带 `android_spruce_key_launch_type`）经 `CameraImageActivity` 拉起 `Camera`。`CameraEntry` 会打开 intent 整数 `mode` 经 `CameraInfoCursor` 映射出的模式，但 PMA110 的映射表里没有大师（`professional`）和 GR。`hook/launch/KeyLaunchMode.java` 给快启键的 intent 放一个表里没有的 `mode`（9000），映射时换成设置里选的模式名（`settings/LaunchModes.java`，模式名取自相机 `mode_data.db`）。

相机把当前模式记在 `pref_camera_mode_key`，下次启动打开它。快启键启动时先记下原记忆模式，这次会话停止（`Camera.onStop`）时若仍停在快启键的模式，就写回原记忆；会话中手动换过的模式照常保留。`pref_camera_mode_key` 的 DataKey 在第一次用到时才解析，钩子安装时解析会让相机卡死。

## 柔光：HDF、黑柔与白柔

三档柔光都由 `libmsnativefilter.so` 的 ProMist 在 HLG 帧上合成：预览走 `MsRenderHDRTexture`（RGBA8 HLG 纹理，散射写入暂存纹理作为滤镜输入），成片走 `MsRenderHardwareBuffer`（P010 硬件缓冲，先 1280×960 缩略图，后台再处理全尺寸）。`SMsEffectParam` +0x48 是柔光开关、+0x4c 是类型：弱 = 1、中 = 0、强 = 2。

替换在“拍摄 → 实验性功能 → 物理柔光”二级页里按挡开关（`soft_light_weak_hdf`、`soft_light_medium_black_mist`、`soft_light_strong_white_mist`，默认关），相机打开（变焦条创建）时以位掩码读入原生层，未开的挡走原厂。弱档为 HDF、中档为 1/4 黑柔、强档为白柔：`soft_light.cpp` 在调用期间关掉原厂 ProMist，先对滤镜的输入帧（大师 LMT 输出）做光学散射，再让美摄在散射后的帧上渲染滤镜（影调、调色盘、胶片），光晕因此在任何滤镜之前由场景光生成：按大师管线的中性色调曲线（内置 gamma 表加六张原厂 LMT 灰轴的平均，逐通道；`soft_light_curve.h`，由 `tools/softlight/gen_curve.py` 生成）把 HLG 信号反解回场景光（18% 灰 = 0.18，传感器削顶约灰上 5.9 档），13 抽头降采样金字塔与逐级帐篷上采样链，每级每通道的权重来自物理光学模拟的蒸馏（`soft_light_weights.h`，由 `tools/softlight/gen_weights.py` 从工作区 `实验\柔光替换\pyramid_weights.json` 生成），HDF 散射约 20%（皮升墨滴，覆盖率 10%，集中在 0.6° 以内；HDF 属于 GR 的 28 mm 镜头，光晕按 28 mm 视场计算、不随变焦变化，黑柔与白柔随当前焦距）、黑柔约 15%（多在 0.3–1.3° 的光晕里，另吸收 18%，按透过率补回）、白柔约 26%（七成在 3° 以外，成乳白雾），Hybrid Raw 里已削顶的光源比记录值亮（RAWMax 台灯按削顶最少的通道至少 1.8 倍），HDF 按 2.6 倍真实亮度处理：接近削顶的像素送入金字塔前按峰值通道放大（削顶下 0.5 档起线性升到 2.6），周围约 0.1° 的平均亮度在削顶下 0.3 档以内时直透光也放大到 2.6 倍（按邻域均值判断，纹理不被拉开），压肩把光源压成一片白；光晕由光源的真实亮度撑起，散射比例因此只需约 20%，画面其余部分不发雾。黑柔与白柔的削顶像素按记录值散射：大师帧里被照亮的白色表面也会削顶，经宽光晕放大会像光源一样发光。超出传感器削顶的光按峰值通道软压肩，再按同一条曲线编码回 HLG。预览在美摄的 GL 上下文里跑，保存并恢复 GL 状态；成片在 GPU 上算同一套金字塔：模块自己建一个 EGL pbuffer 上下文（调用线程原来的上下文用完即还，互斥串行），输入 P010 或 NV21 平面作为整数纹理上传，着色器按像素算编码值的变化量（色度按 2×2 平均，抖动与 CPU 版用同一个整数哈希），打包成与平面字节一致的 RGBA8 后一次 `glReadPixels` 写回副本，未散射处保持原值，副本交给滤镜渲染。大师模式的 P010 硬件缓冲先被 CPU 锁定、原位处理，GR 的主机缓冲处理其私有副本。没有 EGL 上下文、纹理超过 `GL_MAX_TEXTURE_SIZE`、行距不是 4 的倍数、宽度不满足 4 字节对齐（P010 为 2 的倍数，NV21 为 4 的倍数）、着色器编译失败、出现 GL 错误，或系统属性 `debug.muse.softlight_cpu` 为 1 时，改走 CPU 版（`std::thread` 多线程，同一套金字塔）。

“关闭对比度增强”（`soft_light_no_local_contrast`，默认关闭）在大师模式使用已替换的柔光挡位时，让 HDRTransform 的 `TmcDownTransEF::odtFusionPro` 直接复制全局影调结果，省去局部细节融合；其余模式保持原厂路径。开关在重启相机后生效。

光晕是镜头前的角度，在画面里随焦距缩放：Java 侧（`softlight/SoftLight.java`）在变焦条创建时报 1x、`Zoom.setZoom` 时报当前变焦对应的等效焦距（`common/ZoomFocal.java`，按相机配置的变焦档位插值），原生侧按 log₂(焦距像素数) 在权重表里插值；超出表尾时金字塔基准每倍焦距上移一级。

理光模式用原厂柔光：下拉面板的“柔光”项（`pref_soft_light_menu_switch`）由 `GrModeHooks` 打开，列表（`SoftLight.typesForMode` 按大师模式取）、拍摄请求（`StockSoftLight.installCapture` 补开 `SOFT_LIGHT_OPEN`）和原生侧的大师标记（`SoftLight` 对 `gr` 同样置位）都接上，物理柔光的挡位开关与大师模式共用。弹出的柔光条走滤镜菜单的 `showFilterPanel`，原厂对 `gr` 在该方法里提前返回，容器已在屏幕上却没有走显示流程：`n` 标志不置位，柔光条的触摸监听吞掉所有触摸；面板管理器不计入展开，点空白处不会撤销。柔光模式下 `StockSoftLight.installPanel` 把该方法的模式参数换成 `common` 再放行。顶栏的橙色柔光图标点击只写 `pref_soft_light_seek_bar` 为 off，靠美颜功能的监听打开柔光条，理光没有美颜功能，所以 `GrSoftLightEntry` 把这次写入当作信号，经滤镜 presenter 打开柔光条（`w4(true)`），再按 `ExpandedFilterMenu` 的约定登记为展开（隐藏下方控件、点预览撤销），柔光条的容器淡出时收回。成片走 V1 滤镜节点（`gr_basictone.cpp` 把理光帧转给 `doFilterProcess`），它用主机缓冲渲染：10 位帧走 `MsRenderHDRHostBuffer`（P010，声明 BT.2020 加 HLG、矩阵 BT.601、全范围），8 位帧走 `MsRender`（NV21），CCD 滤镜走 `MsRenderHostBuffer`；元素布局（0xd0 字节）：+0x00/+0x08 两个平面指针，+0x20/+0x24 行距（字节），+0x30/+0x34 宽高，+0x38 类型（1 为 NV21，5 为 P010），+0x44 矩阵，+0x48 范围。`soft_light.cpp` 在这三个入口对输入帧的私有副本做同一套散射再放行，帧编码与大师一致，NV21 的码值放大到 10 位单位后进同一份算法。

## 大师调节栏的颗粒

调节栏在暗角前多一项“颗粒”，条目显示当前强度。点按弹出“强度”“大小”两根并排收起的半尺，照专业模式白平衡的色温／色调双尺（`WbBar`、`ToneBar`，监听 `ScaleBarListener` 用 `Proxy` 实现）：按下哪根展开哪根，另一根与其标题淡出，收起时复原；再点“颗粒”、点其他项或关闭调节栏时隐藏。刻度为参数 ×100，0–100。`hook/masterfilter/MasterGrain` 在菜单构造容器视图前把条目插进条目表；尺与标题加在原厂调节尺的父容器里，复制其布局参数。

默认值照原厂：Portra 400、800T 与三款富士大师 36／70（800T 开霓虹时 36／42），黑白 HC 40／47，正片 25／47，其他滤镜 0／70。强度与大小是模块效果值（`masterlut/ModuleEffects`，见“大师 LUT 槽与对比度”），按所选预设或滤镜保存，-1 为未设置，随预设另存与保存修改。条目自身的值只表示相对基准是否有改动（`EffectMenu.modified` 之前同步），原厂按预设存值的回调对本项拦截；调节栏重置把所选预设的值放回基准。

成片：大师模式最后一个颗粒设置函数（`setPositiveFilterGrain`）之后，当前滤镜设置过才替换原厂颗粒量与大小；原厂无颗粒的滤镜强度大于 0 时填大师彩色胶片那组参数，颗粒量以负数下发。

`OCamFilterMeisheV2::setMesheFilterParam` 只给按名字认识的滤镜设颗粒：`800t.bin`、`fuji-nc.bin`、`fuji_cc.bin`、`fuji-proNegHi.bin`、`ccd_base_cold/warm.bin`，前缀 `portra400`，`800t_master.bin` 与三个富士大师文件，前缀 `blackandwhite_HC_` 或 `positive`。各分支在 `0x1ad02a4` 汇合；`tools/patch_grain_gate.py` 把这里改成跳到代码段尾 `0x2902ea0` 的跳板：颗粒量为负时取反，补上 `x22 = sp + 0x130`，进入黑白／正片的颗粒块 `0x1acfab4`（从 metadata 读全部颗粒参数）。原厂颗粒量都为正，不受影响。

标准不下发滤镜参数，拍照清单也没有滤镜节点（预览决策里被去掉）。强度大于 0 时，`ApsProcessor.createMetaItemInfo` 之后给大师模式的拍照 metadata 补上空的 `filter_type` 和同一组颗粒参数，并把 `aps_algo_filter` 插到应用自建清单里它之后的节点（眼部增强、超级文本、星芒、鱼眼、旋转镜像、移轴、水印）之前。`doFilterProcessV2` 在类型为空且黑柔、星光、复古都关时跳过节点（`0x1ad2e64`）；第二个跳板（`0x2902ec4`）照该函数读 `retro_filter_intensity` 的写法读 `filter_grain_amount`，为负才进入节点，节点不加载 LUT。

## MonoPan50 滤镜

大师滤镜“徕卡风格”里的 MONOPAN 50 是小米 M3 黑白的复刻（代码里叫 MonoPan50），滤镜本身只是入口（`JG_MONOPAN50.cube.rgb.bin`，恒等 LUT，`tools/bake_master_luts.py` 生成），效果在引擎里，预览与成片分别处理：

- 转灰（预览与成片共用）：`master_lut_slots.cpp` 的 Post 槽阶段。LMT 输出沿大师中性曲线（`soft_light_curve.h`）反解回场景光，按 .299/.587/.114 取灰，再沿同一条曲线写回灰色 HLG 信号，不改影调。
- 影调、暗角、颗粒（预览与成片）：`MsRenderHardwareBuffer` 钩子（`soft_light.cpp`）在滤镜节点输出的 P010 上调用 `monopan_grain.cpp`，全程浮点：灰色 HLG 码加 ±0.5 码抖动，经大师中性曲线回到场景光，过 M3 的 Gamma1774（DRC 1 叶子，18% 灰 → 显示码 0.512；表由 `tools/monopan/gen_m3_tone.py` 对原厂 10 位整数叶子做 Savitzky-Golay 平滑后生成 `monopan_tone.h`，数据 `tools/monopan/data/m3_gamma1774.json`、`tools/mastercolor/data/x9u_master_tonecurve.npy`）。
  - 暗角：`libM9PhotoFilter.so` 里 CvStyleEffect 的 `colorDark` 着色器原样移植，八个参数按场景 lux 与变焦从原厂 `leica_filter_param_m3.bin` 查表；lux 取自帧元数据，变焦取自焦距 / 23 mm；x 的宽高比换算改按长边，不依赖缓冲存储方向。大师调节栏的“暗角”开关决定它开不开：`getVigParams`（`gr_basictone.cpp`）读出原厂开关值交给 `monoPanSetVignette`，原厂自己的成片暗角仍清零；预览不单独读开关，沿用最近一次成片报告的值。
  - 颗粒：8 位亮度交给颗粒辅助进程，颗粒相对每个 8 位档位的均值先去掉，再按未量化的显示值补回平滑后的色调偏移，变化量加在暗角后的浮点值上；最后经 `kM3HlgOfDisplay` 写回 HLG，取整前再加 ±0.5 码抖动。调节栏的“颗粒”条目与其“强度”“大小”两根尺在选中该滤镜时隐藏，大师颗粒下发也跳过它。
- 颗粒辅助进程（`monopan_helper.cpp`，CMake 直接编进 `payload/monopan`）：原厂 `libmialgo_monopan.so` 不能在相机进程里跑——它自带 OpenCL 运行时，在相机进程里建不出图像缓冲（`MonopanInit` 把查找表写进空缓冲而崩溃，同一个库在独立进程里完整运行）；库还带自解密外壳，加载时按自己的文件名在 `/proc/<pid>/maps` 里找基址，所以只能由真实文件路径加载（APK 内映射、数据目录映射都不行）。厂商库按名字加载系统 OpenCL，系统链接器只许 `/data/adb` 之外的程序这样做，所以 `service.sh` 开机把进程与库复制到 `/data/local/tmp/monopan`，用 root 从那里起（库与 OpenCL 资产来自 `payload/monopan`，NDK C++ 运行库与 NEEDED 项改名为 `libmpancxx_sh.so`）；相机通过 `files/jiege/monopan/job` 与它交换：`in.y`（8 位亮度）、`req`（宽高，最后写）、`out.y`、`done`（`ok` / `fail`）。辅助进程没有运行或失败时成片只做暗角。
- MONOPAN 50 迫冲（`JG_MONOPAN50PRO.cube.rgb.bin`，同样是恒等 LUT）：影调与暗角同 MONOPAN 50，颗粒换成小米相册 M3 编辑的配置。相册入口 `LegendRefineProcess` 只是 Monopan 的外壳：它的初始化配置从偏移 0x08 起就是 Monopan 的配置，同一份配置经 17U 直出版库给出的灰阶统计与相册库一致，所以辅助进程直接按请求换配置，不带 `liblegendrefine.so`。配置是 density 4、颗粒大小 1.8、mix 0.3、核 7、sigma 0.5、mode 1 与相册的 32 点曲线，效果比直出更粗更重，并带 S 形影调（128 级附近压暗约 24 码，高光抬高约 7 码）。`req` 里的第三个字段是变体（1 MONOPAN 50，2 迫冲）。依据与对照数据见工作区 `研究\文档\M3相册后处理
otes.md`。
- 选中状态（`hook/masterfilter/MonoPan50.java`）：进入大师、预设或滤镜切换、成片请求的滤镜类型三处同步槽参数 `MONOPAN`（0 无、1 MONOPAN 50、2 迫冲）。两个滤镜都隐藏调节栏的“颗粒”项，暗角开关控制 M3 暗角。两个滤镜只在大师模式出现（`FilterEntry.masterOnly`）：拍照与人像的“同步大师滤镜列表”（`NormalMasterMirror`）和相册编辑器的滤镜列表（`GalleryFilters`）都跳过它们。

## 大师与理光的 Pro 挡位

大师的 Auto／Pro 挡位是一个布尔设置（`key_master_mode_auto_option`，true 为 Auto，持久在相机 0 的偏好里），理光继承 ProMode，两个模式读写同一个值。`modestate/ModeStateSplit` 在 `ModeSwitch.switch` 前把当前值以文本存到离开模式的键（`..._jiege_<模式>`），并放回进入模式存过的值；第一次进入的模式沿用当前值。该拆分常开，与闪光灯、实况照片按模式分开用同一套机制。相机进入模式时还有自己的“要不要自动打开实况”的判断（`LivePhoto.autoOn`，按相机内存里一份“用户关闭”状态决定，不看模式存的值），模式存的是关、共享值也已放回关时，这个判断会又把它打开，所以该模式存的是关时跳过它。

大师与理光的 Pro 参数（白平衡、色调、ISO、曝光补偿、快门、对焦及其手动标志）也按模式分开：`modestate/ProParamsSplit` 在 `ModeSwitch.switch` 前把离开模式的参数存成一段文本（`pref_jiege_pro_params_mode_<模式>`），并放回进入模式存过的参数，没有记录的模式从全自动开始；预览准备完成后刷新参数栏显示。读写参数的键由 `common/ProParamStore` 统一提供，与专业预设共用。大师与理光互切时，相机在切换开始阶段对 Pro 参数栏做淡出隐藏，切换结束阶段再按进入模式的挡位显示；两个模式互切很快，淡出动画尚未结束时结束阶段已显示参数栏，随后淡出把它置为不可见，所以 `gr/GrModeHooks` 在这对模式之间跳过开始阶段的隐藏。

大师 Pro 挡位的滤镜面板菜单提供“记忆专业参数”和“另存专业预设”。前者将 ISO、快门、白平衡、色调、曝光补偿和对焦保存到当前滤镜或预设；后者将这些参数与当前滤镜效果保存为新预设。选择条目时恢复其专业参数；“专业预设展开Pro面板”控制是否切换 Pro 挡位，默认关闭。“在滤镜名称卡片进行提示”默认开启，为有专业参数记忆的条目显示 Pro Preset。已有专业参数记录的槽位显示“清除专业参数”，可移除该槽位的记录；当前参数与记录一致时，“记忆专业参数”置灰。参数记录随相机数据保存，删除自定义预设时清除对应记录。

## 大师 LUT 槽与对比度

原厂大师 BasicTone 每帧把风格 LMT、SC（影调 Cont、饱和度 Sat）、CWCM（冷暖 CoWa、青品 CyMa）合成一张表：`CWCM(SC(LMT(x)))`，成片之后再接 ODT（开启时）与暗角，预览无 ODT。模块加两个槽，合成变为 `Post(CWCM(SC(Pre(LMT(x)))))`：Pre 放塑形类（对比度，以后的高光／暗部亮度），Post 放着色类（彩色 Fx 蓝，以后的分离色调、片基），恒等时不改任何调用。各槽是有序的阶段列表，阶段直接作用在原厂表的格点值上。

- native：`app/src/main/cpp/master_lut_slots.cpp`。成片挂 `libBasicTonePhotoX9.so` 的 `BasicTone::MergeLutTet_resize` 与 `BasicTone_OGL::load3DLut<half>`，按源表是否为 LMT（`this+0xd48`）、查找表是 SC∘CWCM（`+0xd58`）还是 ODT（`+0xd50`）分情况套 Pre／Post；只作用于大师帧（`basicToneMasterFrame()`，由 `gr_basictone.cpp` 的 processCore 钩子按帧标记）。预览挂 `libCombineLut.so` 的 `MergeLutTet_resize2rgb`（四线程分段）；原厂四项调节全为 0 时不调用合成，由 Java 侧对返回表套 `Post(Pre())`。
- Java：`hook/masterlut/MasterLutSlots.java` 传参数、按 `Lut3d.load` 的模式名标记大师预览、参数变化时同步调用 `Lut3d.update` 重算预览表（与原厂调节一致，拖动实时生效）。
- 对比度：`hook/masterlut/MasterContrast.java`。条目插在影调之后，用原厂影调图标；影调改用理光影调图标 `gr_mode_effect_tone_icon`。量程 −100..100（`EffectMenu.bipolar`），数值按所选预设或滤镜独立保存：原厂照影调的方式，在 `key_master_mode_current_preset_key` 所指的作用域下写入、恢复和显示条目键 `key_master_mode_effect_muse_contrast`，模块只负责生效（改动、切滤镜后原厂恢复的分发、进入大师、预设变更时读回），重置清零所选预设的值。效果为理光对比度：理光 SC 表 Sat=0 一列 Lut3／Lut4／Lut5，按 `fuseUtilLut` 的方式在节点间线性插值。
- 模块效果值：`masterlut/ModuleEffects` 把对比度与颗粒的强度、大小放进原厂的预设数据模型。值属于所选预设或滤镜（`key_master_mode_current_preset_key`，键名后缀为该作用域），自定义预设 `custom_N` 另有基准 `custom_base_N`，值与基准不同即为已修改；原厂的“已修改”判断与预设记录相等判断（另存为新预设、保存修改据此判定）只看自己的一组固定值，这里把模块的值并进去；另存为新预设时值移到新预设及其基准、源预设回到基准，保存修改时基准取当前值，条目重置回基准。
- 彩色 Fx 蓝：`app/src/main/cpp/master_fx_blue.h`，Post 槽，参数 `MasterLutSlots.Param.FX_BLUE` 0..100（富士弱／强约 50／100）。在 Oklab 里给饱和的蓝加密度：L × (1 − 0.15w)、C × (1 + 0.40w)，色相不变；权重 w = 色相（228°–270° 满，青侧到 190°、紫侧到 295° 余弦归零）× 饱和度 C/L（0.02→0.10，再陡会把色度噪声放大成明暗斑驳）× 明度（L 0.05→0.30）；C/L 0.15→0.35 时彩度增益退掉，已很鲜艳的蓝只加密度；出 P3 色域时在新明度上二分收彩度。离线测试 `tools/offline_tests/run_native.ps1`（主机 MSVC）。

## 理光 GR 的调节阶梯（SC / CWCM）

原厂每帧把 LMT、SC、CWCM 三张表合成一张（`CWCM(SC(LMT(x)))`）再渲染，四项调节就是在这三张表的九张备选里按数值挑表插值：SC 管影调与饱和度，CWCM 管冷暖与青品。九张表的排布是逐通道曲线，不是真正的三维色彩变换：输出 R 只随输入 R 走、G 随 G、B 随 B。

### 白雾（3.1.94 的回归，3.1.95 修掉）

3.1.94 把 GR 树的 SC 直接换成原厂那九张。原厂的 SC 是为**原厂自己的影调树**配的，它到达这张表时暗部已经被打开过一次；而理光的 LMT 本身也是提亮的，两张叠起来等于把黑位开了两次。同一场景实测：

| 配置 | 黑位 p1 | 暗部（<0.20）占比 | 平均亮度 | 局部对比度 |
|---|---|---|---|---|
| 原厂 SC 直拷（3.1.94） | 0.076 | 5.0% | 0.512 | 0.0212 |
| 模块原始表 | 0.035 | 26.2% | 0.428 | 0.0232 |
| 3.1.95 合成 | 0.045 | 25.1% | 0.408 | 0.0230 |

黑位抬高一倍、暗部几乎被清空前，画面就是那层白雾，颜色也跟着发灰。这就是「预览和成片都不清晰、像有一层薄雾」的来源，属于模块回归，不是原厂 bug。

修法：**只借原厂表的通道分离，亮度曲线还用模块自己的**。

    new_c(x) = payload_c(x) + ( stock_c(x) - mean_c stock_c(x) )

每通道减去本表三通道均值，等于把原厂的曝光响应扣掉，只留下 R/G/B 的差异。黑位、平均亮度、对比度都回到模块原来的数值（换了表就查 `python work/grladder.py --check`，黑位应等于 payload 那一行）。反过来把原厂表整条叠上去（`原厂(模块(x))`）就会复现白雾——3.1.94 就是这么写的。

### 饱和度那一行（3.1.96 起真正生效）

先前的结论仍然成立：SAT 轴只换 SC 表，而 **GR 的渲染只取 SC 的亮度，三通道差异被丢弃**（把九张 SC 全改成「R 通道减半」，R 97.7→92.1 的同时 B 117.8→98.6 一起掉）。所以从 SC 上找饱和度这条路是死的，3.1.94 那次「修好了」只是原厂表整体压暗带来的对比度变化。

3.1.96 改为在**预览合成表**上做真正的颜色运算。链路是：`BaseMode.x2` → `Lut3dDataManager.A(value, true)` → `p()` 用 `CombineLutHelper.process` 把 LMT/SC/CWCM 合成一张 64³ 表写进字段 `c`（本机实测 786432 个 float），GL 侧随后上传它。`GrToneParams` 挂在 `p()` 的 after 上，把 `c` 就地按亮度无关的方式重写：

    luma = 0.2627 R + 0.6780 G + 0.0593 B
    out_c = luma + (c - luma) * gain,   gain = 1 + 0.8 * value/40

`value` 是 `x2` 收到的原值（条上是 −4..+4，每档 10，所以满量程 ±40）。本机实测同一画面：−40 → 色度 0.043（近乎灰）、0 → 0.202、+40 → 0.358，而平均亮度 0.405/0.405/0.407 几乎不动——是色度变化，不是又一次对比度把戏。

两个必须记住的细节：

- `p()` 在「值没变」时也会被调用（提前 return），此时 `c` 里还是上一次的结果。所以 after 钩子用采样指纹判断是否真的重建过，否则会把已改写的表当成干净表存下来并再叠一次。
- **离开 GR 时相机不会重算这张表**，改写过的那张会被下一个模式（照片 / 人像）继续用，画面就会一直发艳。因此每次重建都留一份干净的副本（`pristine`），`Lut3d.load` 看到模式不再是 `gr` 时把它写回 `c` 并置脏标志 `i`/`j`。

色相走 CWCM（`iCyMa` 驱动），实测 215.4°→236.0° 正常，与本轮无关。

**成片已生效**（X8U）：静物走 APS + `BasicTone_OGL`，成片侧的注入点是 `master_lut_slots.cpp` 里按帧判定的 `grPost`（`basicToneGrFrame()`）。此前这条链在本机装不上，原因是两个后端（`libBasicTonePhotoX9.so` 与 X8U 的 `libBasicTonePhoto.so`，即 X10 palette）虽是同一个类、成员顺序也一样，但整体相差 `0x208` 字节，而代码里写死的是 X9 的偏移。

X10 后端的偏移是从它自己的 `LMTLutMalloc` / `SCLutMalloc` / `CWCMLutMalloc` / `ODTLutMalloc` / `DitherMalloc` 与 `freeLutCPU` 成对读出来的（写入与清零互相印证），再在 `BasicTone_OGL::loadContext` 的合并调用点上验过：

```
0x058fa0  ldr x1, [x19, #0xf50]   ; src = LMT
0x058fa4  ldr x2, [x19, #0xf60]   ; lut = SC
0x058fa8  ldr x3, [x19, #0x10e8]  ; dst = SC∘CWCM
0x058fb8  bl  BasicTone::MergeLutTet_resize
```

| 成员 | X9 | X10 |
|---|---|---|
| path | 0x008 | 0x008 |
| Dither | 0xd40 | 0xf48 |
| **LMT** | 0xd48 | **0xf50** |
| ODT | 0xd50 | 0xf58 |
| SC | 0xd58 | 0xf60 |
| CWCM | 0xd60 | 0xf68 |
| frame LMT | 0xd70 | 0xf78 |
| loader cache key | 0xeb0 | 0x10b8 |

布局由 `native_hooks.h` 的 `BasicToneLayout` 描述，`basicToneLayout(soname)` 按库名选；`onLibraryLoadedForLutSlots` 不再按机型一刀切，而是「谁先加载谁拥有钩子」。同一张表也供 `gr_basictone.cpp` 的 `applyProfilePath` 用——那里原来把 `-1` 写进 `object+0xeb0`，在 X10 上那是 **SC 节点数**（`SCLutMalloc` 用 `ldrsw` 读它算 `count*12` 字节），写 -1 会算出一个天文数字的分配量；现在按布局写 `0x10b8`。

实测（同一会话、只改饱和度这一项）：

| | mean(max-min) | mean(HSV S) |
|---|---|---|
| 旧构建 sat 0 | 0.2002 | 0.5556 |
| 新构建 sat 0 | 0.2095 | 0.5654 |
| 新构建 sat +40 | 0.3143 | 0.7103 |
| 3.1.97 sat 0 | 0.2010 | 0.5386 |
| 3.1.97 sat +40 | 0.3301 | 0.6898 |

换构建本身只动 +4.6 %，饱和度带来 +50 %（`max-min`）/ +26 %（HSV S）；3.1.97 这一轮是 +64 % / +28 %，说明「每帧堆分配改线程内复用缓冲」那次重构没有改变数值。日志同时给出 `MasterLutSlots: capture hooks on libBasicTonePhoto.so: LMT +0xf50 SC +0xf60 ODT +0xf58 key +0x10b8` 与 `GR capture merge via resize on X10 palette: LMT +0xf50, 1 stages`。

**那条 merge 日志为什么要打印入口名**：成片合并有两个入口（`BasicTone::MergeLutTet_resize` 与 `BasicTone_OGL::load3DLut`），X9 与 X10 不一定走同一个。原来只在 `resize` 里打印，一旦后端走 `load3D`，日志就完全沉默，看起来像「成片链路没接通」，而实际上颜色是对的——本轮就被这个假象误导过一次。现在两个入口共用 `announceGrMerge()`，每进程一条，带 `via resize` / `via load3D`。实测 X8U 的 X10 后端走的是 `resize`。

其它模式不受影响：`Slots.pre/post` 只在 master 参数非零时才有内容，X8U 上 master 参数恒为 0，因此非 GR 帧的 `chainFor` 两条链都是空，`resize` 直接透传。预览侧更彻底：`resize2Rgb` 只在 `previewKind == 1`（master）时才加 stage，理光模式的表是在 Java 的 `GrToneParams` 里饱和的（`previewKind == 2` → 两条链都空），所以 GR 预览走的是纯透传，不增加任何每帧成本。

### 打包前的内存与卡顿检查

出包前必跑，规则写在 `.workbuddy-ai/memory/MEMORY.md`。3.1.97 的实测：

**内存**（理光 GR 模式连拍 40 张，`dumpsys meminfo com.oplus.camera`）：

| 采样点 | Native Heap Alloc | Dalvik Alloc | Total PSS |
|---|---|---|---|
| 起始 | 228 835 | 23 899 | 622 997 |
| 10 张 | 258 829 | 24 752 | 614 042 |
| 20 张 | 313 756 | 24 532 | 673 323 |
| 40 张 | **249 457** | 24 089 | 602 620 |

判据不是「涨没涨」，而是「回不回头」：第 40 张比第 20 张低了 64 MB，Dalvik 全程 24 MB 平，说明前 20 张的上涨是成片缓冲池在预热，不是泄漏。只看前 20 张会误判——这轮差点就这么判了。

**卡顿**（`dumpsys SurfaceFlinger --timestats`，30 s 窗口）：

| 模式 | 预览层帧数 | fps | droppedFrames | jankyFrames |
|---|---|---|---|---|
| 理光 GR | 724 / 30 s | 24.1（取景偏暗）→ 30.4 | 0 | 0 |
| POP（对照） | 913 / 15 s | 60.9 | 0 | 0 |

GR 预览封顶 30 fps，POP 60 fps，是模式本身的取景管线差异，不是掉帧：`droppedFrames=0` 表示每个入队缓冲都被合成器按时呈现了。`dumpsys gfxinfo` 在相机上不可靠——静态取景时 HWUI 一帧都不重绘，会显示 `Total frames rendered: 0`，别拿它当结论。

**这次检查修掉的三处**：

1. `resize2Rgb` 原来每次调用 `new float[3·n³]`，33³ 时 431 KB，预览 4 线程 × 30 fps ≈ 50 MB/s 的分配抖动 → 改为 `thread_local std::vector` 复用（`scratchFor`）。
2. `resize()` / `load3D()` 原来每帧构造 `std::vector<float> input(...)` → 同上。
3. `applyPlanar` 参数从 `const std::vector<Stage>&` 改成 `std::initializer_list`，省掉每帧的临时 vector 构造；`gr_basictone.cpp` 的 `frameProfiles` 加 512 条上限兜底，超限清空并打一条 `profile map trimmed at 512 entries`。

### 其它

- `payload/gr_adjustment_lmt` 的 36 张表（SC + CWCM × 16/32）全部由 `work/grladder.py` 生成，基线是 `work/orig_payload`（从 git 恢复的模块原表）。换 payload 前先跑 `--check`，再 `--write`。
- `hook/gr/GrToneParams`：`BaseMode.x2`（饱和度）与 `e6`（色相）把「写 `Lut3dDataManager` 重建表」和「发布 `KEY_MASTER_MODE_SATURATION` / `KEY_MASTER_MODE_CYAN_MAGENTA`」两步藏在 `"vibe".equals(k())` 后面，理光走 else 只写 Camera2 的 control key，而理光不吃那条 key。这个钩子在理光模式下于原方法前置补上那两步，原厂分支原样保留（APS 侧参数会跟随，日志 `iSaturation,iContrast` 从恒 `-25_75` 变成跟随）；饱和度另外由 `p()` 上的表改写实现，见上。日志会打印 `rebuilt=i/j, table=786432, ready=O/X`，用来判断这次到底重算没有。
- `master_lut_slots.cpp` 的机型关卡已经取消，改成按后端布局分派：**预览侧**（`libCombineLut` 的 `MergeLutTet_resize2rgb`，纯参数函数、不碰对象字段）在所有机型装载；**成片侧**（`MergeLutTet_resize` / `load3DLut`，按对象字段取 LMT/SC/ODT）在两个后端上都装，偏移由 `basicToneLayout(soname)` 给出（X9 `0xd48/0xd58/0xd50`，X10 `0xf50/0xf60/0xf58`）。`native_entry.cpp` 的 `sweepLoaded` 只对本模块需要、又在本模块注册前就已经 dlopen 的库（`libCombineLut.so` / `libBasicTonePhotoX9.so`）补一次分派——**不要**对所有已映射库分派，那样会在 libc 钩子还没就绪时装 hook，启动即 SIGSEGV（pc=0）。X8U 的 `libBasicTonePhoto.so` 是首次拍照时才 dlopen 的，走正常的加载回调即可（日志 `capture hooks on libBasicTonePhoto.so` 为证），不需要进 sweep。
- `persist.omnicam.lutprobe=1` 打开 `LutProbe` 的调用计数（哪个 TH 合并入口在跑）。测完记得清掉。
- `persist.omnicam.grsat` / `persist.omnicam.grhue` 可以绕过参数条直接把数值喂给 `x2` / `e6`，量测时用；参数条的图标与行位置随状态漂移，纯点按容易点到模式条上，本轮被假阴性坑过多次。
- 想确认当前在不在理光模式，别信眼睛：`work/grbar.py` 读模式条像素，打印每个标签的 x 范围与是否选中（文字带固定在本机 y=2150..2210）。

## 快速切换滤镜面板

大师模式的右下入口（单击打开预设卡片）和带调色盘的模式的右下入口（单击打开调色盘），按设置“拉起快速切换滤镜面板”（`filter_panel_trigger`：无 / 上滑（默认）/ 长按）弹出原厂旧滤镜条，即移轴模式单击打开的 `effects_menu_panel`；单击不变。`hook/filterpanel/LegacyFilterPanel` 在 `MenuRightButton`（`camera_menu_right_enter_button`）上挂长按与触摸监听。上滑沿手机长边朝顶端（按屏幕旋转换算，横屏也一样），超过 24 dp 打开，并给按钮补发取消，单击与长按都不再触发。

列表：卡片和调色盘页是 `FilterPresenter` 同一套“风格页”（`styleMode`）。大师模式是预设列表（自定义预设在前，之后每个可见滤镜一个内置预设，`CameraFilterPresets`），调色盘是调色盘的滤镜。打开期间置调色盘列表标志（`FilterPresenter.paletteList`）；条目在 `FilterHelper.setImageResourceHorizontal` 处替换：大师模式按预设页构造，自定义预设显示预设名；名称同卡片：目录滤镜用目录标题，“无”显示为“标准”。滤镜条渲染器只在当前项变化时重画名称纹理（`FilterNameMarquee.updateMarqueeParams`），每次构建前把 `mCurFilterIndex` 置 -1。选中按卡片滑动的原厂顺序套用（`EffectStylePageIndicator` 消息 3：`clampStyle`、`beginPresetSwitch`、`storeStyle`、`applyFilter(styleFilter)`、`syncPalette`、`markPresetSwitchReady`、`StylePager.sync`），各页带着原位参数、自定义预设参数、调色盘与柔光记忆；滑动中同一帧的多次选中只套用停下的那一页。

打开：
- 有美颜功能的模式（拍照等）走移轴入口的原厂路径 `FaceBeautyUIManager.t(3)` → `FaceBeautyBaseMenu.C` → `BaseMode.C7` → `FilterPresenter.showMenu`，只在 `showMenu` 内让调色盘（`FilterPresenter.palette`）与大师卡片（`com.oplus.feature.effect.style.support`）答否，菜单就落到滤镜条；隐藏下方控件、点空白退出都由美颜菜单负责。美颜菜单对象随支持美颜的模式创建，换模式后可能残留，所以路径按模式选，不按对象是否存在。
- 没有美颜功能的模式（大师、理光）里，滤镜菜单按 `filterpanel/ExpandedFilterMenu` 的约定展开，旧滤镜条与理光的柔光条共用。美颜菜单正是隐藏控件的一方（`t()` 末尾 `CameraUIManager.F9` → `CameraControlUI.Wg(true)`），也是点空白退出的一方（`TouchEventManager.d8` 只在 `EffectPanelUIContainer.isExpanded()` 为真时收起效果面板，而只有美颜菜单答真；滤镜菜单既不答也不处理 `w8`）。这里滤镜菜单直接显示滤镜条，效果面板展开 `pref_filter_menu`（`EffectPanelUi.expand`：收起模式栏与入口按钮），记下快门、缩略图、切换镜头、侧快门的可见性后调 `Wg(true)`。打开期间效果面板 `isExpanded()` 答真，收起消息（`EffectPanelBase.revoke`）让滤镜菜单 `hideAnimated(true)`。
- 大师预览流是套大师色彩之前的 HDR 帧，缩略图会发灰，美摄菜单 SDK 还会对每一项走 HDR 路径。照原厂对 XPAN 的处理，打开期间新建的 `GLModelParam` 设 `setNeedBasicToneConvert(true)`，先用本模式的基础色调 LUT 转成 2D 纹理。

绘制窗口：美摄菜单 SDK 每帧把所有条目画一遍，52 项时大师预览从 30 fps 降到约 20 fps（拍照模式约 26 fps，移轴原生面板不降）。渲染器可以只画一个下标区间（`MeisheRender.drawFiltersFrame` 的 start / end，-1, -1 为全部），SDK 自己的窗口（`mFilterItemDrawCount`，配置 `com.oplus.filter.item.draw.count`，本机未配）按 `rect.top` 找中心，而滤镜条沿 x 排列、`top` 相同，窗口会停在开头几项，不能用。打开期间按滤镜条滚动位置（SDK 绘制收到的 `mCurrPosition`，经 `FilterStrip.indexAt`）取居中项前后各 4 项作为区间。列表本身不动：渲染器按列表缓存每项资源、取第一项的圆角，内容一变就整体重建。

结束：滤镜条容器进入 `FADING_OUT` / `HIDDEN`（`BottomEffectContainer.setVisibilityState`，覆盖所有隐藏路径），或相机自己显示菜单（面板开着时单击入口打开卡片或调色盘）。恢复调色盘列表标志；大师模式再把原来可见的控件经各自方法带 150 ms 动画放回（`ControlUi.mainShutter`、`thumbnail`、`switchCamera`、`sideShutter`、`sideShutterEnabled`），效果面板收起（`EffectPanelUi.collapse`，模式栏回来）。

## 快捷滑条（EV）

大师与理光的全屏取景里，滤镜入口按钮上方有一把竖直的刻度尺，调当前挡位的曝光补偿（`hook/quickruler`）。刻线是横线，两端渐隐，指针是固定的一根哈苏橙横线，推动的是刻度带；收起时刻线密，手指一放上去（没有单独的展开动作）刻线铺开、显示范围拉长，抬手收拢。数值在上端、“EV”在下端，字号字体读自顶栏“EV 0.0”的数值（`oplus_setting_bar_left` 里的 `tv_second`），文字实心。

- 开关：设置页“拍摄 → 取景 → EV 快捷滑条”（`ModuleSettings.QUICK_EV_RULER`，默认开）；关闭后相机打开时不创建这把尺，改设置会重启相机。
- 显示条件：模式为大师（`professional`）或理光（`gr`），入口按钮完全显示（自身与各级父级透明度乘积大于 0.99），`ExpandedFilterMenu.expanded()` 为假。每帧在 `onPreDraw` 里判断，面板一开始展开的那一帧尺就隐藏，没有过渡。
- 位置：机身自然坐标里，入口按钮正上方居中，不随屏幕旋转改变物理位置，旋转时整把尺随屏幕转，只有数值与“EV”两处文字反向转回正读。原厂在横屏下把入口按钮自身旋转了，`getLocationInWindow` 只带动左上角，所以按钮中心沿各级父级的矩阵逐级换算（`QuickRuler.centerOf`）。理光模式隐藏右入口按钮，位置由左入口按钮推算：左按钮外缘与右按钮外缘左右镜像，右按钮中心 x = 自然宽 − 左按钮左缘 − 按钮边长/2，与大师模式一致。
- 拖动：长按“EV”约 0.45 秒（震动，“EV”变橙）后可自由拖动，松手按中心所在半边吸附到入口按钮那一列或它的镜像列（`OvershootInterpolator`，260 ms）。左右列与高度偏移竖屏、横屏各记一份，存在相机自己的 `jiege_quick_ruler` 偏好里。双击数值回到 0。尺所在区域申请系统返回手势排除。
- 值与相机同步：不自写存储，调用相机自带的不混淆类 `com.oplus.camera.util.AndroidTestAdapter`（用 `Activity` 与 `CameraManager` 实例化）。Auto 挡（`key_master_mode_auto_option` 为真）：`getSupportedGlobalEvList` 取选项表（`-3.0` … `+3.0`），`setGlobalEvValue` 写（相机按当前模式名分开存，所以大师与理光数值独立、实时生效），`getCurrentGlobalEvValue` 读；写入后用符号 `TopLeftMenu.updateEv`（`CameraMenuContainerTopLeft` 里按文字更新顶栏 EV 条目的方法）刷新顶栏读数。Pro 挡：`getProfessionalList` 取 EV 选项（整数 −18…18，按 Auto 挡选项表最大值除以最后一个序号换算成 EV，即每档 1/6），`setProfessionalParameter` 写，`getProfessionalExposureCompensation` 读，写入后 `ProParamStore.refreshPanel` 刷新原厂 Pro 条。选项表按“模式 + 挡位”各读一次；尺的刻度按选项序号计，文字用相机的写法（Auto 挡原样，Pro 挡为换算后的 EV），每 `round(1/EV 步长)` 档一根长线。
- 每 150 ms 读一次相机当前值显示在尺上，原厂控件改 EV 时尺跟着变。

## 专业视频 OpenGate

OG 是全幅读出的专业视频（X10 布局）。App 在 OG 下不走多摄（SAT），每颗镜头单独打开物理相机，会话 opmode 为 `0x800B`，开 HDR 或 10bit 时为 `0x830B`。开放超广、主摄、3x 长焦三颗镜头，与原厂电影模式用物理单摄跑视频的三颗相同；10x 超长焦不开 OG。

- UI layer（`payload/og/camera.oemlayer.uilayer.so`，`tools/opengate/uilayer/`）：会话里有 4080×3064 或 4096×3072 视频流时，把选传感器模式用的 caps 键换成私有键 `0x800000`（保留 Dolby 位 `0x2000` 和 60fps 位 `0x0200`；30fps 下超广带单曝光位 `0x0002`，主摄、长焦带 DCG 位 `0x0040`）。只有 `post-fs-data.sh` 插入映射行成功（`merged/og_ready`）后，`post-mount.sh` 才挂载它。
- HW 配置（开机时在现行文件上插入，`payload/og/`）：
  - 私有键映射到各镜头与 4K 同读出的全幅模式：主摄 7、长焦 3；超广 30fps 走单曝光模式 2（与原厂 4K 超广一样不做两帧合成：暗处 AEC 会退到单曝光，若传感器仍是两帧模式，没用的短帧参与合成就会截黑），60fps 走 3；
  - 三颗镜头的物理单摄 `0x800B` 会话各加一行 SHDR，拿到和 4K 一样的 HDR 合成；
- 调校（`tools/opengate/build_opengate.py` 从上一版 payload 生成）：全幅模式的 usecase 2（实时）和 usecase 0（OG 离线 IPE `OplusOfflineReprocess` 用的是 usecase 0）下，feature1 节点引用 4K 专业视频的 feature1 节点：
  - 主摄 21 / 31；
  - 超广 mode 2 引用 4K 的 11 / 14（SDR、Log 用 11，HDR 用 14）；
  - 长焦 18 / 27。

  只引用真实节点。超广 mode 2 自带 feature1 53/55 节点，先改到该节点下没有任何请求会用的值，再挂引用。
- 菜单（`camera_unit_feature_config.protobuf`）：`rear_main`、`rear_wide`、`rear_tele`、`rear_sat` 四个单元加 `video_size_open_gate`，并带 X10 的画幅规则；OG 时帧率 [60,120] 改为 30。`rear_ultra_tele` 不加。
- 功能列表 `master.video.feature.list` 扩到 17 项：
  - 14：OG；
  - 15：OG 下"增强"防抖改为光学防抖；
  - 16：OG 下的超广。

  第 17 项是 X10 的基础 ISO 表，不开。
- 帧率：X10 的 App 把 OG 当 1080p 判断能否 60fps，全幅模式只有 30fps。`hook/video/OpenGateFps` 让 `VideoMode.isSupport60Fps` 在 OG 下返回 false。
- 镜头：OG 下专业视频走物理单摄会话，它的变焦配置（`MasterVideoMode.zoomConfig`）在机器有超长焦时打开 10x 入口。`hook/video/OpenGateLenses` 在画幅为 `video_size_open_gate` 时关掉这个入口（`ZoomConfig.ultraTele`）。
- 关闭：在模块目录 touch `disable_opengate`。

## 自然模式：落日特调与长焦反差

两项都在“拍照模式自然化”下，由 `hook/natural/NaturalMode` 在 `files/jiege/natural` 里保持文件与设置一致。

- 关闭落日特调（`sunset_off.cpp`，标志文件 `sunset_off`）：
  - `libOPAlgoCamHybridRaw.so` 的 `TmcSunsetDetection::CheckSunset` 以 `isSunset = 网络分数 > 0.6` 结束。在导出函数里找唯一一处 0.6 比较后的 `cset wN, gt`，改为 `mov wN, wzr`，分类器恒判“不是落日”：不选落日 AITM，CvTmc 不进落日模式（≥ 10 倍的预截断、上采样边缘回注、特征统计里的落日开关）。
  - `persist.camera.hybridraw.SunsetEnhance` 读到 `1`（钩 `__system_property_get`），跳过橙黄提饱和。
  - 上层场景识别传入的落日状态（10 倍以上多帧 `teleSunSet`、25 倍以上跳过 LDR 增强）不归分类器管，不受影响。
- 关闭长焦反差增强（tuning json）：`TMCParamsSet.highZoomLceContrastParam`（10–20 / 20–30 / 30–60 / ≥ 60 倍，原厂 1.2 / 1.3 / 1.4 / 1.6）与 `hightZoom200MLceParm` 全部改为 1。
- 关闭超长焦 AI 超分（`gan_off.cpp`，标志文件 `gan_off`）：`HybridRawImplStage2::processCore` 向虚函数 `enhanceDecision` 要第二段路线：1 `jddEnhancerProcess`、2 pro 双线性缩放、3 `ganSDProcess`（GAN 超分，60 倍以上为扩散模型）、4 Stage2 PostSR，其余为 `YUVBicubicResize`。导出函数 `enhanceDecision` 加内联钩子，标志文件存在时把返回的 3 改成 0，整张走双三次缩放（原厂调试属性 `persist.camera.hybridraw.stage2` 落在同一路线）。GAN 与扩散共用路线 3，无法只关其一。

## AI 灵感构图（`hook/aicomposition`）

相机自带构图引擎 `OplusAICompositionHelper` 依赖厂商 native，本机用不了；相机的特性清单（主菜单入口）与配置位 `com.oplus.feature.aicomposition.*.support` 已放行，所以只换引擎。设置“拍摄 → 实验性功能 → AI灵感构图”（`ai_composition_cloud`，默认关，相机打开时读入）。

- 云端：系统 AI 单元的 `cloud_ai_shot_suggestions`（相册同款）。AIUnit SDK 要求检测器与连接器是子类，`tools/aibridge` 编译出 `assets/aiunit_bridge.dex`（`python tools/aibridge/build.py`，占位类只供编译，dex 里只有 `local.jiege.aiunit` 两个类），`AiCompositionCloud` 用 `InMemoryDexClassLoader`（父加载器为相机）从模块 APK 取出并加载。SDK 的混淆成员按形状查找：连接器上收动作接口的方法、输入槽上 `(Bitmap, Boolean)→int`、检测器上收输入槽的处理方法、槽里的字符串字段。
- 请求 `{"aiCapData":{"zoom":1.0,"maxZoom":6.0,"sensor":[0,0,0],"lang":…}}`；答复 `{"data":{"zoom","center","reason"}}`，`center` 在 768×1024 画布上，换算成相机要的 `{"outputNum":1,"crops":[{"zoom","srcCrop","compositionDesc"…}]}`。
- 取图：构图缓冲不是 GPU 可采样纹理，用相机的 `HardwareBufferUtils.copyHardwareBufferToBitmap` 转软件位图。处理器入口（符号 `AiCompositionHelper.feed`，调用 `runCompositionStreaming` 的那个方法）收三个缓冲：768×1024 RGB_888（送给引擎的那个，转出来是空的）、768×1024 RGBA_8888（预览帧，云端要的是这个）、360×480（跟踪用），钩子记下第二个。
- 送入：`runCompositionStreaming` 在原生失败后，在后台线程向云端要建议（总等待 20 秒），经相机自己的流式回调以事件 1、2 送入。原厂本地引擎（X10 的 lite2 视觉语言模型）一次推理最多写出两个框（`box_a`、`box_b`），两框 IoU ≥ 0.75 就丢掉倍率小的那个；云端一次只给一个，所以并发问两次（每路各建一对检测器与连接器；两路共用一对时会拿到同一个答复），按同一规则合并（`AiCompositionCloud.merge`），倍率低于 1.2 的按 1.2 算（相机丢弃更小的裁剪）。一轮构图只问一轮云端（`reset` 后再问）：每帧重算会被判成画面剧变而退出。
- 变焦：进入构图前相机自己退到 1X（`startRealSceneComposition` → `executeZoomOutBeforeComposition`，到 1X 后等预览稳定再取帧），超出构图范围的变焦会取消构图；云端的倍率是相对 1X 的建议，由相机推到该倍率。这是原厂流程，模块不碰变焦。
- 跟踪：`initializeTracker` / `track` 由 `AiCompositionAttitude` 接管。原厂每帧把旋转矢量传感器的姿态四元数（w, x, y, z，设备到世界，`vb.u` 300 帧环形缓冲按帧时间戳取最近一条）连同 360×480 的跟踪帧尺寸、变焦倍率（初始化时）、锚点像素交给引擎；这里取同一份四元数，按针孔模型把锚点的视线从起始姿态转到当前姿态再投影回像素（1X 焦距按 23 mm 等效、对角线 43.27 mm，乘变焦倍率），不自己开传感器。没有姿态或目标转到相机背后时保持上一个位置。返回的第四个值必须是 3（锁定），否则状态机判定画面变化较大而退出。
## 卸载与清理（`module/uninstall*.sh`，3.1.2 从 Muse 移植）

Opus 原先没有卸载脚本：管理器删模块只删 `/data/adb/modules/ricoh_pop_x9u`，其余全部留在设备上——相机与相册里暂存的资源、`override_config_data.xml` 的 9 个特性键、`persist.omnicam.*`、`/data/adb/omnicam_opus/merged`、`/data/local/tmp/monopan` 和跑着的 `monopan_helper`。照 Muse 的做法补齐：

| 文件 | 作用 |
|---|---|
| `uninstall.sh` | 入口。按更新标记分流：标记在（或 `modules_update/<id>` 在）＝原位更新，只做保守清理，**不卸载设置应用**；否则引用 `uninstall_full.sh` 做完整清理 |
| `uninstall_full.sh` | 完整清理库：解绑本模块的按文件挂载、删合并目录、清相机/相册暂存数据与偏好键、清 `persist.omnicam.*`、停 `monopan_helper`、删 `/data/local/tmp/monopan`；设置应用默认保留（`pm clear` 保 LSPosed 登记），`OMNICAM_PURGE_APP=1` 才真删 |
| `customize.sh` | 刷入时若已存在同 ID 模块，写 `/data/adb/.omnicam_opus_update` |
| `service.sh` | 首次开机后清掉该标记（有 `modules_update` 待装时保留），使之后的 `uninstall.sh` 被识别为真正删除 |

两条硬约束：

- **绝不整块 `umount /odm/lib64`**。mountify 把所有模块合并成一块 overlay，整块卸载会把 `OPlusHapticsEnhancer`（欧加真马达振动增强）的 `liboplusvibratoreffect.so` 一起撤掉，而它自己的临时工作区在 `metamount.sh` 结尾已被摘除，这一坏就是到下次开机。Muse 在 r155 踩过这个坑（`docs/HAPTICS_CONFLICT.md`）。Opus 的卸载只按文件解绑自己的目标（`/odm/etc/camera/*`、`/odm/lib64/<自己的库>`、`/vendor/lib64/camera/components/*`），`post-mount.sh` 末尾再用 `restore_foreign_lib64` 把别的模块 `system/odm/lib64` 里的库按 md5 差异逐文件补回。
- **只删自己的名字**。相册的 `watermark_master/{more_series,phocus,leica_series,leica}`、`earth_explorer`、`ricoh_gr_styles` 里可能同时有原厂文件，清理时按 payload 里的文件名逐个删（`purge_payload_names`），不做整目录 `rm -rf`。

## 刷入后立即生效（`module/apply-now.sh`，3.1.3）

`post-fs-data.sh` 只在**真实开机**时由 init 的 `post-fs-data` 触发器调用。这带来两个容易搞错的事实：

- **软重启刷新不了绑定。** `setprop ctl.restart zygote` / `stop; start` 只重启用户态，init 不会重跑 `post-fs-data` 触发器。Muse 的 `tools/after_reboot_201.sh` 之所以在重启 zygote 之后还要"replaying native mounts"，就是这个原因。
- **原位刷入会留下死 inode。** KernelSU 装模块是把 `/data/adb/modules/<id>` 整体删掉重解压。凡是源文件在模块目录里的绑定，刷完后仍指向被删掉的 inode。PKJ110 上有四条（三份配置走 `payload_pkj110`，`com.qti.stats.caflogicaldriver.so` 走当代 `payload_pkj110_201`）；目录类的合并资源不受影响，因为源在 `/data/adb/omnicam_opus/merged`。

`apply-now.sh` 在 init 的全局挂载命名空间完整重放 `post-fs-data.sh` 与 `post-mount.sh`，不需要任何重启。Mountify、NoMount、Hybrid Mount 和 OverlayFS 都走这条路径；后者不能再只靠 `post-fs-data.sh` 完成接管：

| 步骤 | 说明 |
|---|---|
| 停相机 + `stop vendor.camera-provider` | 重绑期间每个目标有几毫秒回落到原厂文件；provider 停下来也才能把旧绑定卸干净（否则 `umount` 报 EBUSY，`post-fs-data.sh` 会再叠一层，正是要清的旧 inode 叠在上面） |
| `umount -l` 目标 | 懒卸载，先把旧层摘掉，避免叠加 |
| 跑 `post-fs-data.sh` | 重建运行期树并处理本模块已有绑定与 NoMount 规则，可重复执行 |
| 跑 `post-mount.sh` | 让 NoMount、Hybrid Mount、OverlayFS 或逐文件回退完成最终接管，并选择对应机型与固件的后端库 |
| 内容与标签校验 | 逐条比对 live 与它该来自的 payload，并校验 SELinux 类型；出 `STALE` 就保持相机关闭。目标→来源是显式列出的，不按文件名猜——两代 payload 目录里都有同名库 |
| `start vendor.camera-provider` | 只有完整成功后恢复。服务名是 `vendor.camera-provider`，进程名才是 `vendor.qti.camera.provider-service_64`，`stop`/`start` 只认前者 |

`--check` 只打印每条目标从哪挂来（`module` / `stock` / `other`），不动设备；`--keep-camera` 跳过停相机。

结论：**升级模块不需要硬重启，也不需要软重启**。刷 zip → `apply-now.sh` → 开相机。X8U 是临时 Root、未解锁 BL，硬重启会掉 Root，任何时候都不能拿硬重启兜底；X9U 虽然是永久 Root，也使用同一套安全原位更新流程。Hook 代码与重启无关，LSPosed 从已安装的 `local.jiege.camera` 读模块，`customize.sh` 刷入时就把 APK 装好了。完整兼容边界见 [`METAMODULE-COMPATIBILITY.md`](METAMODULE-COMPATIBILITY.md)。

## 设备快照与对比（`tools/device_snapshot.sh`）

升级/卸载前后要能一眼看出"是绑定丢了"还是"相机自己变了"，所以把可观测状态一次性抓成文本：

```
bash tools/device_snapshot.sh take before-uninstall   # 采集，落在 work/snapshots/<label>/
bash tools/device_snapshot.sh take after-flash
bash tools/device_snapshot.sh diff before-uninstall after-flash
```

采集脚本在手机上以 root 跑，只读（`md5sum` / `getprop` / `find` / `dumpsys`），产出 30 来个文本文件：

| 文件 | 抓什么 |
|---|---|
| `binds.txt` / `binds_stacked.txt` | 挂载表（源 → 目标）；后者只列同一目标被叠多层的，正常应为空 |
| `module_files.md5` / `scripts/` | 模块目录整棵树的 md5，以及根目录脚本正文 |
| `props.txt` | `persist.omnicam.*`、`persist.vendor.camera.*`、`persist.camera.*`、`vendor.debug.camera.*` |
| `odm_configs.md5` / `odm_libs.md5` | 相机当前**实际读到**的配置与库指纹（跟 payload 比就知道是不是回落原厂了） |
| `packages.txt` | 相机 / 相册 / 设置应用的 versionCode、codePath、安装时间 |
| `merged_tree.txt` / `merged.md5` | `/data/adb/omnicam_opus` 合并资源树 |
| `app_data.txt` | 相机、相册沙箱里本模块留下的目录与偏好 |
| `logs/` | `bind.log`、`mount.log`、`install.log`、相机/相册的两个偏好 xml、LSPosed 的 `modules_config.db` |
| `lsposed_inject.txt` | 相机进程 maps 里的 lsposed 命中数、实际加载的模块 APK 路径 |

`diff` 只比文本、跳过 `meta.txt`（时间/uptime），路径与 md5 都是稳定的，所以差异就是真差异。

## 卸载旧版再刷入的注意点（3.1.3 起）

- **旧包（≤3.1.2 之前装到设备上的那份）目录里没有 `uninstall.sh`。** 管理器删模块只会删 `/data/adb/modules/ricoh_pop_x9u`，四条从模块目录直接 bind 的目标全部指向被删掉的 inode，相机要读到坏配置——而这台机器不能硬重启来救。所以卸载前先把 3.1.3 的 `uninstall.sh` + `uninstall_full.sh` 推进旧目录，让删除走完整清理（解绑、删合并目录、清属性）。
- 完整清理默认**保留设置应用、只 `pm clear`**（`pm uninstall` 换 codePath 会让 LSPosed 丢掉登记）；用户的模块设置会一起被清空，这是预期代价。
- 卸载完成到刷入新版之间，相机读的是原厂配置：GR / POP / 调色盘等功能会消失，属正常。这期间不要硬重启。
- 刷入后先 `apply-now.sh --check` 看四条目标是不是 `module`，再 `take after-flash` + `diff` 与 `before-uninstall` 对照。

## 卸载实测（3.1.4，PKJ110 真机）

卸载路径：先把 3.1.3 的 `uninstall.sh` + `uninstall_full.sh` 推进旧模块目录（旧包本身没有这两个脚本），再以 root 执行 `sh /data/adb/modules/ricoh_pop_x9u/uninstall.sh`；因为没有 `/data/adb/.omnicam_opus_update` 标记，走的是完整清理分支。

结果（`work/snapshots/before-uninstall` → `after-uninstall` 对比）：

| 项 | 卸载前 | 卸载后 |
|---|---|---|
| 挂载 | 11 条 | 4 条（振动库、`/odm/lib64/hw`、dex2oat×2） |
| `/odm/etc/camera/config` 三份 | payload 指纹 | **原厂指纹** |
| `com.qti.stats.caflogicaldriver.so` | payload | 原厂 |
| `persist.omnicam.*` | 127 个键 | 0 |
| `/data/adb/omnicam_opus` | 存在 | 已删 |
| 相机模式列表 | 含理光GR / POP / 大师 | 只剩原厂（夜景/高像素/全景/…/XPan） |

关键校验：`liboplusvibratoreffect.so` 的 live md5 与 `OPlusHapticsEnhancer` 源文件一致（`7c8f5a41…`），整块 `/odm/lib64` 从未被卸载。

**修掉一个漏清 bug**：`purge_payload_names` 原来只遍历 payload 顶层的普通文件，而 `payload/leica_watermark` **顶层没有任何文件**（只有 `fonts/` 和 `leica/<id>/`），于是 319 个 Leica 水印资源一个都没删。改为按相对路径递归镜像删除，再从深到浅 `rmdir` 空目录（`rmdir` 只有空目录才成功，所以共用目录里的原厂文件能保住）。重跑后相册 `watermark_master/{more_series,leica_series,leica,phocus,earth_explorer}` 与 `ricoh_gr_styles` 全部归零，剩下的 35 个文件时间戳早于模块安装，是相册自己的资源。

卸载后不重启直接开相机：预览正常，模式列表回原厂。LSPosed 侧有 `UnmountedGuard`，检测到模块文件未挂载就把功能关掉，所以不会因为"有 hook 没 payload"崩。

刷入新版（3.1.4+）不需要硬重启也不需要软重启：`apply-now.sh` 重放绑定；`service.sh` 负责的相册/相机资源投放（GR 样式、水印、master color 等）只在开机时跑，想立刻恢复得软重启一次（`su -c 'stop; start'`，不丢 root），否则等下次正常开机。### 切滤镜 + 调色盘：换成 Muse 的做法（3.4.1，2026-12-07）

对照 `E:\OmniCam-Muse-main` 后确认，Muse 那条路根本**不经过**出问题的阶段：它不是在原厂 SDK 上打钩子，而是

1. `service.sh` 把一份 `com.oplus.camera.unit.sdk.jar` 铺到相册私有目录 `files/jiege_ipu/`（root 属主、只读、`restorecon` 后按目录取 MLS 类别 —— 少了这一步相册读不到）；
2. `GalleryColorPalette.replaceSdkLoader()` 找到相册里加载该 jar 的 `BaseDexClassLoader`，换成自己用 `ClassLoaderFactory.createClassLoader` 建的那个；
3. `p010PathOnly()` 接管 `PaletteProcessUnitSDK.processImage`，自建 EGL 上下文渲染；`restyleDirectly()`/`swapSrcInput()`/`GalleryFilters.install()` 都挂到新 loader 的类上。

Opus 这边原来是 `hookSdkLoader()` + `masterWithoutTransformData()`，即**在原厂 SDK 内部打钩子** —— 切过滤镜之后就是在这条链上画不出来（彩屏 → 黑屏 → 定住）。现在整份 `GalleryColorPalette` 换成了 Muse 的实现，实测**切滤镜 + 划调色盘在同一会话里可用**（黑屏/定住消失）。

铺的 jar 用**本机自己那份** `/product/framework/com.oplus.camera.unit.sdk.jar`（5 353 759 B，md5 `069e5cfc232343d7c640e7f8c0472efc`），不是 Muse 仓库里带的（5 357 287 B，md5 `1d7f8ecb…`，那是另一版固件的）。

**颜色仍偏红（未解决）**：相册里调色盘随「影调越小、饱和度越大」越来越红，而**相机内**同一组滑杆的预览是正确的。已排除：EGL 渲染（`persist.omnicam.paletteegl=0` 仍红）、清空 HDR 变换数据（`palettehdr=1` 反而更红）、按 Display P3 解码（无变化）。定位到的关键对照：**关掉输入替换**（`persist.omnicam.paletteswap=0`）后颜色基本正常、但方向/尺寸不对 —— 说明问题在交给调色盘的那张**输入位图**：我们自己解码的是 Ultra HDR 文件的**主图（SDR base）**，而相册显示、并据以调色的是**合成后的 HDR 图**；饱和度作用在偏暗的 base 上就会推成红色。

因此 3.4.1 末尾改成：`GalleryPaletteScope.capturedMainDecode(template)` 先走 `uprightInput()` —— **直接用管线自己那张输入位图，只做旋正**（`Bitmap.createBitmap(input, …, matrix, true)` 保留 config 与色彩空间），文件解码只作为「输入太小、是缩略代理」时的兜底。这一版**还没上机验证**（手机当时不在手边），下次先按上面的对照走一遍：正常 → 收工；仍偏红 → 下一步查 SDK 的饱和度数学（`CombineLutProcessUnitSDK` 里 palette 的 tone/sat 是作用在哪条曲线上的），必要时把 tone/sat 从 SDK 手里接过来自己做（`restyleDirectly` 里已经有一份 Java 实现在做这件事，现在是线性光版本）。

三个诊断开关（都不写进默认行为）：
- `persist.omnicam.paletteswap` —— `0` 时不替换调色盘输入位图（对照颜色用）
- `persist.omnicam.paletteegl` —— `0` 时不接管 `processImage`（对照 EGL 渲染用）
- `persist.omnicam.palettehdr` —— `1` 时清空大师照片的 `hdr_transform_data`（默认关；开着偏红更明显）


