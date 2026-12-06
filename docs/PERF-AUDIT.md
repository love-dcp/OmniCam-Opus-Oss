# 相机卡顿与内存泄漏审计（2026-12-06，3.2.00）

网友反馈“相机卡顿”。这一轮把模块里**每帧/每次拍摄**的路径挨个审了一遍（C++ 原生钩子 + Java/Kotlin 钩子），
修掉确定有代价的地方，并记录下已知但本次没动的点。判据只有两条：这条路径多久跑一次，跑一次花多少。

## 一、修掉的（按影响排序）

### 1. `natural_mode.cpp`：`open()` 钩子里做 dl_iterate_phdr —— 会 ANR（已修）

`naturalRemapPath()` 是 `open/openat` 钩子的后端，每次相机打开调参表都会进来。第一版在里面调了
`applyEps()` 和 `applyLce()`，两者首次执行都要 `dl_iterate_phdr`——而 `open()` 可能在动态链接器持锁时被调用
（调参表就是库加载期读的）。结果：**拍一张就卡死成 ANR**。

- 现在 `naturalRemapPath()` 只决定路径，不碰任何补丁；
- 两个补丁合并到 `schedulePatches()`：一个 detached worker、`patchPending` 去重；
- 触发点只有库加载回调、模式切换、变焦跨越 10× 三处，都不在 `open()` 里、也不在 UI 线程上改代码页。

### 2. `natural_lce.cpp`：每次 clSetKernelArg 都要 clock_gettime（已修）

`clSetKernelArg` 每帧几百次，原实现是「两个原子 + `steady_clock::now()` + 再一个原子」；
`clCreateKernel` 上还有一条**无条件**的 `dl_iterate_phdr` 重试（ICD 未解析前每次都走），以及每次建内核都打一行日志。

- 标志刷新改成计数器门控（每 1024 次读一次文件），per-call 只剩一个 relaxed add；
- 计数器与 family 统计改成 `oclprobe` 属性门控；
- “LCE kernel seen” 改成每种内核只打一次；
- ICD 重试改成最多 8 次（`icdAttempts`），失败后不再在热路径上走 `dl_iterate_phdr`。

### 3. `soft_light.cpp`（HDF / 黑柔 / 白柔）：每帧 ~29 次 `glGetUniformLocation`（已修）

预览每帧都要取一遍 uniform 位置（驱动侧字符串哈希 + GL 锁），还有每帧一次的
`std::vector<GpuTextureInfo>` 堆分配，以及一个“链接失败就每帧重新编译所有 shader”的循环。

- 位置缓存 `loc(program, name)`：名字是字面量，地址稳定，命中是一次线性扫描（thread-local，192 项）；
- `inputs` 改成复用的 thread-local 向量；
- `GlPipeline::failed` 哨兵：链接失败后不再每帧重试。

### 4. `soft_light.cpp`：GL 上下文表只增不减（泄漏，已修）

`gPipelines` / `scratch` 以 `EGLContext` 为键、**从不删**。预览上下文一换，旧条目就钉住一整套金字塔
（RGBA16F 的 l0 + 3 级 + ups）给一个已经销毁的上下文，还会在句柄复用时把失效的 GL 名字发给新帧。

- 新增 `pruneStaleContexts(ctx)`：上下文一变就丢掉非当前上下文的条目（刻意**不** `glDeleteTextures`——
  GL 对象随上下文一起消失，在另一个上下文里删它们是错误）。

### 5. `film_proproc.cpp`：每次 trace 都 stat + fopen + fprintf + fclose（已修）

`filmTrace()` 在正常使用里也有调用（每次拍摄/快图）。文件写入改成由
`persist.omnicam.filmtrace=1` 门控；logcat 那一条始终保留（问题反馈就是引它的）。

### 6. `fill_light_probe.cpp`：每 200 次调用打一行日志，永不停止（已修）

人像散景预处理的 YUV 入口。改成开头几行 + 1000/5000/20000 三个里程碑，之后静默。

### 7. `FilterCards.java`：每张卡片每次取类型都走一遍 `getStackTrace()`（已修）

滤镜卡片条的卡片型号 getter 被反复调用，原实现每次调用都 `Thread.currentThread().getStackTrace()`
（分配整个栈）再逐帧比对类名/方法名。改成给 `Card.isFilmCard` / `Card.layout` 挂一个
thread-local 标记，getter 只读标记——语义一样，栈分配没了。

### 8. `GrEffectValues.java`：以厂商对象为强键的静态 Map（泄漏，已修）

`panels` / `listeners` 以 GR 面板与监听器对象为键、从不清理；每个 value 指向行表 → View → Activity，
一次重绑就钉住一整页。改成 `Collections.synchronizedMap(new WeakHashMap<>())`。

### 9. `master_color.cpp`：烘焙失败会每帧重试（已修，3.2.01）

`masterColorPreparePath()` 在 `open()` 里被调用，发现 `LMTLut0` 不存在就同步烘焙（引擎 + 多线程生成 ~19 MB 表）。
**失败时**下一帧又从头再来一遍——一次坏的 key 会把预览拖成幻灯片。现在把失败按 `key.bin` 的 mtime 记下来，
key 不变就不再重试；key 变了立即允许重试。

### 10. `DataStore.java`：每次读写都 `findClass` + `getInstance`（已修，3.2.01）

`DataManager` 是进程级单例，但 `manager()` 每次都重新解析类并调 `getInstance`。焦点峰值、滤镜条、GR 行都在每帧读它。
现在缓存单例（双重检查；每个进程各自的 classloader，不存在跨进程串用）。

### 11. `master_lut_slots.cpp`：每次预览合成拷 3·n³ 浮点（已修，3.2.01）

`GetFloatArrayElements` 把 33³×3 = 431 KB 拷一份再改。改成 `GetPrimitiveArrayCritical` 钉住原数组（临界区里没有
JNI 调用、没有分配，只有两趟算术），失败时回退到拷贝版本。

### 12. `bigalloc_trace.cpp`：部分安装的兜底会吃掉整个进程的 malloc（已修，3.2.01）

`free` 钩上而 `malloc` 没钩上时，所有分配会走 256 KB 静态 arena，超过就返回 null。现在**先确认七个符号全部解析成功**，
再开始安装任何一个。

## 二、审计过、确认没问题的地方

- `pop_path_remap.cpp` 的 `remap()` 常见路径（规则都不匹配）：5–6 次 `strcmp`，没有 `access`/`stat`、没有锁、
  没有格式化——比一次 `open` 系统调用便宜两个数量级。
- `bigalloc_trace.cpp` 默认**关闭**（要 `files/jiege/bigalloc` 标记文件才装钩子）。
- `natural_lce.cpp` 的内核句柄缓存是 1024 槽直接映射，固定 8 KB，不增长。
- `gr_basictone.cpp` 的 `frameProfiles` 有 512 上限，`processCore` 里会 erase。
- `master_core.cpp`：没有每帧入口；`lookCache` 三个就清、`nodeLuma` 按 5 个 id 键控；`bake` 的线程都 join。

## 三、已知但本轮没动（附理由）

| 位置 | 问题 | 为什么先不动 |
|---|---|---|
| `master_color.cpp` `masterColorPreparePath` | 命中 master 目录时可能在 `open()` 里同步烘焙 ~19 MB 表 | 只在用户开了大师色彩时命中，且改成立即返回会改变首帧行为（会先给原厂表），需要单独一轮实测 |
| `film_proproc.cpp` CL program 表 | 以 CL context 为键，上下文销毁后条目不释放 | `~Program` 会 `clReleaseProgram`，对着已销毁的上下文释放可能崩；要先确认 api 句柄生命周期 |
| `ccm_dump.cpp` `frames[]` | 早退路径上留 `FILE*`/CL buffer/`rows` | 只在 `captureDumpCcm` 探针打开时跑 |
| `bigalloc_trace.cpp` | `free` 成功而 `malloc` 失败时全走 256 KB 静态 arena | 只在探针打开时安装；属于调试工具的健壮性 |
| `MasterPalette` / `GrScaleBar` / `GrParamDock` | 自续期的 120–600 ms 主线程轮询；`MasterPalette` 每次 tick 重挂 pre-draw 监听 | 只在大师页/GR 页存在时跑，且重挂监听是为了应对观察者被重建；改动要动它们的重建逻辑，风险高于收益 |
| `ProFocusPeaking` / `LegacyFilterPanel` | 每帧反射调用（专业模式峰值对焦、滤镜条绘制） | 只在对应面板显示时跑；缓存反射对象要动它们的打开/关闭时序，留待下一轮 |
| `master_lut_slots.cpp` `nativePreviewEnd` | 每次预览合成 `GetFloatArrayElements` 拷 3·n³ | 用 `GetPrimitiveArrayCritical` 能省一次拷贝，但临界区里有两次全表遍历，GC 停顿风险要实测 |

## 四、设备实测（PKJ110）

### 按模式（3.2.01 之前一轮：3.2.00 + DataStore/烘焙修复，`SurfaceFlinger --timestats` 20 s）

| 模式 | 预览层 | 帧数 | 掉帧 | 卡帧 |
|---|---|---|---|---|
| 照片 1× | 30.18 fps | 751 | 0 | 0 |
| 大师 | 24.78 fps | 495 | 0 | 0 |
| 专业 | 28.90 fps | 543 | 0 | 0 |
| GR | 24.79 fps | 494 | 0 | 0 |
| 视频 | 62.28 fps | 1205 | 0 | 0 |

单拍耗时：照片 1× 1.5–2.3 s、大师 1.3 s、专业 1.1–1.2 s、GR 1.2–1.3 s；引擎本身 2–220 ms。
（各模式那层 UI 偶有 `appUnattributedJankyFrames`，是模式切换/面板动画，与模块无关。）

### 空闲预览 6 分钟（照片模式，不碰手机，每分钟采一次 `dumpsys meminfo`，KB）

```
 0.0 min  native=188922 dalvik=29604 total=485995
 1.0 min  native=191031 (+2109)
 2.0 min  native=155950 (-32972)
 3.0 min  native=126686 (-62236)
 4.0 min  native=125908 (-63014)
 5.0 min  native=125704 (-63218)
 6.0 min  native=125020 (-63902)
 拍一张后  native=154100
```

空闲预览不但不涨，还一路降到 125 MB 后稳定——**预览路径没有慢漏**；拍一张回到 154 MB 是成片缓冲池，属正常。

### 连拍 40 张（debug 包，每 10 张采样）

`Native 132371 → 140855(20) → 115574(30) → 161115(40)`，采样点落在连拍进行中，第 40 张读到的 161 MB 是缓冲池高水位；
**结束 25 s 后回落 42–52 MB**。

### release 包（3.2.00 / 3.2.01，R8）

装包后模块正常加载、`status` 出现 `lce: zeroed`（JNI 名与 native 钩子没被混淆掉）、1× 连拍/单拍无 ANR 无崩溃；
Native 峰值 101 MB → 空闲 48 MB。

## 五、纪律

- **探针用完要清**：`persist.omnicam.natural.srprobe` / `oclprobe` / `loglut.preview` / `filldebug` /
  `natural.srkeep` / `filmtrace` 开着都会逐帧打日志或写文件，用户当场能感觉到卡。
  `work/natural/clear_props.sh` 一次清完（空值必须写成设备上的脚本再 `su -c sh`，adb 多层转义会吃掉空串）。
- 不要在拍摄中的设备上跑全盘 `find`：这次把 `com.heytap.accessory` 拖进了系统 ANR。
