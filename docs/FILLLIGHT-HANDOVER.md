# AI 人像补光 · 交接文档（2026-12-01 17:45 收尾）

> 给下一个接手的人：先读本文，再读 `docs/FILLLIGHT.md`（前置历史与已证伪路线）。
> 目标没变：**拍前/拍下就完成的补光**，不是相册那种拍后修图。

---

## 0. 一句话现状

云端补光通道**已经打通了一半**：从相机进程成功调起系统 AI 单元 `cloud_fill_light`，插件本体（`FillLightEngine.processInner`）确实被拉起并返回 `kErrorNone`。
**但插件读到的 `methodType` 是空字符串**，于是它走「methodType is null」分支直接返回、不上传、不给图 —— 这是当前唯一的阻塞点。

另外：即使云端拿到图，**当前落点（`FormatConverter.getDataFromHardwareBuffer`）也到不了成片**（已用 JPEG 段结构证明）。两件事必须都解决才算功能闭环。

---

## 1. 本轮（17:00–17:45）实测记录

### 1.1 环境

| 项 | 值 |
|---|---|
| 设备 | PKJ110（Find X8 Ultra），`adb` 序列号 `95c2d261` |
| root | KernelSU，`su -c` 可用（`uid=0`，`context=u:r:ksu:s0`） |
| 模块 | `module/omnicam-muse-Opus-3.1.60.apk`（versionCode 586） |
| 系统属性 | `persist.omnicam.fillcloud=1`、`persist.omnicam.fillstill=0` |
| 相机进程 | 重启后 pid 如 7138 / 26425，不重启设备 |
| 插件 | `/data/user/0/com.oplus.aiunit/files/Plugin/185618458/1014/plugin-cloud_fill_light-185618458-1014-full-domestic-33-aall-release.apk`（2 929 170 B） |

### 1.2 用户反馈「刚刚拍的两张好像有点效果」——已核实：**不是本模块的效果**

拉了 `IMG20261201172436 / 172448 / 172635` 三张 + 一张更早的 `164429` 做对照：

| 文件 | 尺寸 | 段结构 |
|---|---|---|
| 164429（早） | 4928×6560 | APP1 13429 / APP1 955 / APP2 88 / **APP2 564** / APP4 65535 / APP4 3113 / DQT / SOF / DHT / SOS |
| 172436 | 4928×6560 | APP1 13759 / 955 / 88 / **564** / 65535 / 2071 / … |
| 172448 | 4928×6560 | APP1 13503 / 955 / 88 / **564** / 65535 / 3134 / … |
| 172635 | 4928×6560 | APP1 13602 / 955 / 88 / **564** / 65535 / 2161 / … |

四张的 APP2 厂商段（88 + 564）**都完好无损**，尺寸都是原生 32 MP。
`Bitmap.compress` 重编码绝不会写出 OPPO 的 APP2，所以：

> **结论：这三张照片没有任何一张带本模块的补光字节。** 用户看到的「有点效果」是同一场景不同曝光/对焦的视觉差异，不是补光。

日志同向印证：17:24:49、17:26:35、17:26:36 三次都是 `FillLightCloud: no imgUrl in the answer`。

---

## 2. 云端链路：已验证打通的部分

### 2.1 相机侧确实发起了调用

```
LSPosedFramework: FillLightCloud: process returned kErrorNone
AIUnit-60-SubScheduleCoord: onProcessAdmit: allow cloud_fill_light
AIUnit-60-PluginCloudUnit(cloud_fill_light): preCheck ... checkErrorCode=kErrorNone
AIUnit-60-PluginCloudUnit(cloud_fill_light): process: checkCode = kErrorNone
AIUnit-Plugin-FillLightEngine: FILLLIGHT process: com.oplus.aiunit.core.FramePackage@xxxx
AIUnit-Plugin-FillLightEngine: FILLLIGHT FillLightEngine processInner
AIUnit-60-PluginCloudUnit(cloud_fill_light): process end ... cost 3, code: ProcessResult(errCode=0)
```

**这推翻了「相机 APK 里没有 aiunit/filllight 包就走不通」的早期悲观判断。**
通用 `cloud_fill_light` 单元 + bridge 反射这条路是通的。

### 2.2 但插件立刻退出

```
AIUnit-Plugin-FillLightEngine: methodType        ← 注意后面是空的
AIUnit-Plugin-FillLightEngine: FILLLIGHT FillLightEngine processInner
（然后是 process end cost 0~3 ms，没有上传日志）
```

`cost 0 ms` / `cost 3 ms` + 无 `FILLLIGHT uploadTask pic start` = 根本没走上传。
对照插件里的分支：`process, methodType is null` → `sendErrorCallbackMessage` → 直接 `return`。

---

## 3. 根因分析（本轮最有价值的结论）

### 3.1 插件侧：它读的是**双前缀** key

`plugin-cloud_fill_light` 反汇编（`FillLightEngine.processInner`，方法体 192 code units）确认：

```
131a94: invoke-virtual {v5}, FramePackage.getParamPackage()      // 拿 ParamPackage
131a9c: const-string v2, "custom::custom::filllight_method"      // 双前缀！
131aa0: invoke-virtual {v1, v2}, ParamPackage.getParamStr(String)
```

**关键**：`FramePackage.getParamStr(k)` 只是转发给 `ParamPackage.getParamStr(k)`，
而 `ParamPackage.getParamStr` 的实现是**直接 `mPackageInfo.containsKey(k)`，不加任何前缀**：

```
12e88c: iget-object v0, v1, ParamPackage.mPackageInfo:Map
12e890: invoke-interface {v0, v2}, Map.containsKey(Object)
   ...命中且是 String 就返回，否则 const-string v1, ""（空串）   ← 这就是 methodType 为空的来源
```

所以插件要求 map 里的 key **字面等于** `custom::custom::filllight_method`。

### 3.2 SDK 侧：`FrameInputSlot` 的 setter 会**自己加一次**前缀

`base.k`（= `FrameInputSlot`，`source_file_idx` 反查）唯一的两参 String 方法：

```
com.oplus.aiunit.core.base.k.i:(Ljava/lang/String;Ljava/lang/String;)V
133ca4: const-string v0, "custom::"
133ca8: invoke-virtual {v0, v2}, String.concat(String)     // "custom::" + key
133cb4: invoke-virtual {v1, v2}, ParamPackage.setParam(k, v)   // k = 拼好的
```

→ 我传 `custom::filllight_method`，实际写入 `custom::custom::filllight_method` —— **理论上正好匹配插件**。

### 3.3 参数传递链是完整的（逐层核对过）

```
AiClient.process(k input, l output)                       // 两参版本
  → AiClient.process(k, l, FramePackage)                  // 11b5b2
      → applyFramePackage(k, v9)                          // 11b65e
          → FramePackage.mergeParam(inputSlot.d)          // 11b0b8（d = input 的 ParamPackage）
              → ParamPackage.mergeParam(pp)               // 12ebe8
                  → for (entry : pp.getParamMap()) setParam(key, value)   // 12ec3c，不改 key
```

`mergeParam` 只是逐条 `setParam`，**不会二次加前缀**。链路上没有任何一处丢参数。

### 3.4 所以最可能的问题在「反射选错了方法」

`FillLightCloud.stringSetter(inputSlot)` 用形状找 `(String,String)->void`：

```java
for (Method method : slot.getMethods()) {
    Class<?>[] types = method.getParameterTypes();
    if (types.length == 2 && types[0] == String.class && types[1] == String.class
        && method.getReturnType() == void.class) return method;
}
```

`base.k` 的公开方法只有：`h(Bitmap,Boolean)int`、`i(String,String)void`、`j(IProcessCallback$Stub)void`、`k(Bitmap)void`、`l(int)ErrorCode`。
`getMethods()` 还会带 `Object.equals(Object)`。**按类型筛应该只命中 `i`**，但仍需实测确认（见第 5 节第一步）。

其他待排除项：
- `input` 的运行时类是否真的是 `base.k`（子类 `a8/a`、`com.oplus.aiunit.aikit.base.aisdk.common.h`、`core/base/b` 都已查过，不是输入槽）；
- `createInputSlot()` 是否真是 `FrameDetector` 上的那个（`691961` 行确认返回 `base.k`）。

### 3.5 另一个高度可疑点：`getParamInt` 拿到的是 String

`cloudFillLight` 里：

```
131608: const-string v0, "timeoutValue"
13160c: invoke-virtual {v13, v0}, FramePackage.getParamInt(String)
131614: const-string v0, "needGainmap"
131618: invoke-virtual {v13, v0}, FramePackage.getParamInt(String)
```

而我的代码写的是 **字符串**：

```java
setParam.invoke(input, "timeoutValue", Integer.toString(PLUGIN_TIMEOUT_MS));  // "30000"
setParam.invoke(input, "needGainmap", "0");
setParam.invoke(input, "connectMode", "SYNC");
```

`ParamPackage.setParam` 对非 Parcelable/IBinder 的值会 `String.valueOf(obj)` 存成 String。
`getParamInt` 若做 `(Integer) map.get(key)` 会 ClassCastException 或返回 0。

- **`timeoutValue` 存成 String → 极可能被杀成 0 → 插件内部等 0 ms 就超时**，这能解释 `cost 0/3 ms` 的两种耗时；
- **`connectMode` 用 `getParamStr` 读**（`13168e` 行），String 是对的，这个没问题；
- **`needGainmap` 用 `getParamInt` 读**，也要给 Integer。

> **所以第一步要做的两件事一起改**：
> 1. `timeoutValue` / `needGainmap` / `asyncPollInterval` 传 **Integer**，不要 `Integer.toString(...)`；
> 2. 加日志把 `input.d.getParamMap()` 与反射选中的 `setParam` 方法名打出来（代码已改好，见 4.2）。

### 3.6 插件读的其余 key（供核对，全部来自 `cloudFillLight` 反汇编）

| key（插件读的原文） | 读取方式 | 我给的值 | 备注 |
|---|---|---|---|
| `custom::custom::filllight_method` | `getParamStr` | `method_fill_light` | **必须让写入端产出双前缀** |
| `custom::requestId` | `getParamStr` | `omnicam_<ms>` | 插件按它去重/取消 |
| `custom::uid` | `getParamStr` | `ro.oud.uid` 或包名 | |
| `custom::pkg` | `getParamStr` | `com.oplus.camera` | |
| `custom::filllight_callback_type` | `getParamStr` | `callback_method_on_result` | 插件值域：`callback_method_on_data` / `on_error` / `on_process` / `on_result` / `on_submit` / `study_album` |
| `timeoutValue` | **`getParamInt`** | 需给 Integer | |
| `needGainmap` | **`getParamInt`** | 需给 Integer | 0 = 不要 gainmap |
| `relightAgain` | `getParamStr` | 未设 | 可空 |
| `connectMode` | `getParamStr` | `"SYNC"` | `"ASYNC"` 走异步分支，否则走 CountDownLatch 同步分支 |
| `asyncPollInterval` | `getParamInt`（`method_set_interval_time` 分支） | 需给 Integer | |
| `package::config_uuid` | `getParamStr` | 未设 | 插件新建 FramePackage 时用它 |

### 3.7 输出形态（已确认）

插件把结果写进**自己 new 的 `FramePackage`** 的共享内存：

```
131726: new-instance v4, com.oplus.aiunit.core.FramePackage
13172a: const-string v0, "package::config_uuid"
131736: invoke-direct {v4, v0}, FramePackage.<init>(String)
```

最终通过 `IAIMessenger.send(FramePackage)` 回传，共享内存键：

- `imgUrl` → **JPEG 字节**（不是 Bitmap）
- `gainmapUrl` → JPEG 字节（`needGainmap=1` 时才有）

当前代码读的是 `output.framePackage.removeShareMemory("imgUrl")`，
日志 `AIUnit-SDK(camera)-FramePackage: removeShareMemory: not found for imgUrl` 说明**读的位置是对的，只是没人往里放**。

---

## 4. 代码现状

### 4.1 文件清单

| 文件 | 状态 |
|---|---|
| `app/src/main/java/local/jiege/hook/filllight/FillLightCloud.java` | **本轮主力**。云端客户端，已能发起调用，卡在 methodType |
| `app/src/main/java/local/jiege/hook/filllight/FillLight.java` | 分流层，`fillcloud` / `fillstill` 两个属性门限 |
| `app/src/main/java/local/jiege/hook/filllight/FillLightEngine.java` | 本地经典补光，离线兜底，未动 |
| `app/src/main/java/local/jiege/hook/filllight/FillLightFaces.java` | 人脸胶囊（`FaceView.onDraw` + 500 ms 轮询），未动 |
| `app/src/main/java/local/jiege/hook/aicomposition/AiCompositionCloud.java` | **只读参考**。云端搬运通道的样板，本轮照抄 |
| `tools/aibridge/src/local/jiege/aiunit/CloudDetector.java` / `CloudConnector.java` | 单元无关薄壳，直接复用 |
| `assets/aiunit_bridge.dex` | 由 `python tools/aibridge/build.py` 生成 |

### 4.2 本轮已改但**尚未编译验证**的两处诊断

改动在 `FillLightCloud.java`，内容：

1. `ensure()` 末尾的日志加了方法名与槽类名：
```java
Log.i(TAG, "cloud channel ready unit=" + UNIT
    + " paramSetter=" + (setParam == null ? "-" : setParam.toString())
    + " slotClass=" + createInput.getReturnType().getName());
```

2. `run()` 里在 `process` 之前打印参数 map：
```java
Log.i(TAG, "params written, map=" + paramMap(input));
```
并新增辅助方法：
```java
private static String paramMap(Object input) {
    try {
        Field field = input.getClass().getField("d");      // base.k.d : ParamPackage
        Object params = field.get(input);
        if (params == null) return "null";
        Method map = params.getClass().getMethod("getParamMap");
        return String.valueOf(map.invoke(params));
    } catch (Throwable error) {
        return "unreadable: " + error;
    }
}
```

### 4.3 ⚠️ 编译踩到的坑（务必先解决再谈验证）

`./gradlew assembleRelease` 反复报 **`minifyReleaseWithR8 UP-TO-DATE`**，
即使源码时间戳已更新（17:41 改、17:41 编译），产物 `app/build/outputs/apk/release/app-release-unsigned.apk`
**字节数仍是 8 810 747，与改动前完全相同**，说明改动没进产物。

已尝试无效：`touch` 源文件、`./gradlew --stop`。
最后一次 `./gradlew assembleRelease --rerun-tasks` 被超时中断（SIGTERM），**状态未知**。

下一步建议：
```bash
cd /g/OmniCam-Opus-Oss-main
./gradlew --stop
./gradlew clean assembleRelease      # 先 clean，最稳
# 或至少：删 app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar 相关缓存后重跑
```
产物大小应变化，否则说明改的源文件没进 sourceSet。

### 4.4 签名与装机（命令已跑通，可直接复制）

```bash
export MSYS_NO_PATHCONV=1
cd /g/OmniCam-Opus-Oss-main
SIGNER="C:/Users/Mr-DCP/AppData/Local/Android/Sdk/build-tools/36.0.0/apksigner.bat"
KS="C:/Users/Mr-DCP/.android/debug.keystore"
"$SIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out module/omnicam-muse-Opus-3.1.60.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

adb install -r module/omnicam-muse-Opus-3.1.60.apk
adb shell am force-stop com.oplus.camera
adb shell am start -a android.media.action.STILL_IMAGE_CAMERA \
  -n com.oplus.camera/.component.CameraImageActivity
```

注意：keystore 必须用 **Windows 路径** `C:/Users/...`，`$HOME/.android/...` 形式 apksigner 读不到。

### 4.5 实测辅助

- 界面已确认：人像模式下「人脸补光」胶囊显示在**顶部栏水平居中**，坐标约 `(540, 492)`；
- 快门按钮约 `(540, 1873)`，可直接 `adb shell input tap 540 1873` 拍照；
- 抓日志：
```bash
adb logcat -c && adb shell input tap 540 1873 && sleep 8
adb logcat -d | grep -aE "FillLightCloud|FILLLIGHT|FillLight:|CloudFill"
```
- 插件日志在 **aiunit 进程**（pid 会变），不在相机进程，全量 `adb logcat` 里搜 `AIUnit-Plugin-FillLightEngine`。

---

## 5. 下一步：按顺序做

### 第一步（必做，10 分钟）——确认参数到底进没进 map

1. 修 4.3 的编译缓存问题；
2. 装机跑一次，看两条新日志：
   - `paramSetter=` 后面是不是 `public final void com.oplus.aiunit.core.base.k.i(java.lang.String, java.lang.String)`
   - `params written, map={...}` 里有没有 `custom::custom::filllight_method=method_fill_light`
3. 三种结果对应三种走法：

| 观察 | 结论 | 动作 |
|---|---|---|
| map 里有双前缀 key，但插件仍读到空 | 参数没到插件那侧（序列化/跨进程丢失） | 改用 `FramePackage` 上的包装：等 `process` 内部 `applyFramePackage` 后再设，或直接 hook `FramePackage.getParamStr` 在相机侧兜底注入 |
| map 里是**单前缀** `custom::filllight_method` | `setParam` 反射没走到 `base.k.i`，而是走到了 `ParamPackage.setParam` | 改成先 `input.d` 拿 ParamPackage，直接 `setParam("custom::custom::filllight_method", ...)` |
| map 里没有该 key | `stringSetter` 选错方法 | 打开 4.2 的 `paramSetter=` 日志已能看到，按名字硬编码 `getMethod("i", String.class, String.class)` |

### 第二步——把三个 int 参数改成 Integer

```java
setParam.invoke(input, "timeoutValue", PLUGIN_TIMEOUT_MS);      // int
setParam.invoke(input, "needGainmap", 0);                        // int
setParam.invoke(input, "asyncPollInterval", 1000);               // int
```
（`connectMode` / `filllight_callback_type` / `requestId` / `uid` / `pkg` 保持 String）

改完后插件日志应出现 `FILLLIGHT uploadTask pic start.`、`FILLLIGHT TIMESTR reqId:`、
`FILLLIGHT upload Picture cost time:`，耗时从 3 ms 变成秒级。

### 第三步——拿到图之后，解决「到不了成片」

`FormatConverter.getDataFromHardwareBuffer` 已证明是中间副本（3072×4096），落盘是 4928×6560。
真正的落盘点（前一轮已定位，尚未挂钩）：

| 目标 | 说明 |
|---|---|
| `com.oplus.camera.picturestore.CameraPicture.i:[B` | JPEG 字节字段 |
| `lin/r.Z(CameraPicture, ContentValues)` | 唯二写 `i` 的地方之一（另一处是构造函数清零）；在 `updateImage` 之后才把 `i` 置 null |
| `lin/r.K(CameraPicture, Z, Lom/n1$a, ContentValues, Lin/r$g) -> Uri` | 写盘入口 |
| 同类的 `j:[B`、`U/V:Landroid/graphics/Bitmap`、`k:Landroid/hardware/HardwareBuffer` | 旁路字段，改 `i` 时注意一致性 |

建议在 `lin/r.Z` 的 **before** 拿 `CameraPicture.m(i)`，替换成补光后的字节。
风险：会破坏 APP2/APP4 厂商段与实况照片 MPF —— 若必须保留，走「只替换 SOS 熵编码数据段 + 保留原 APP 段」的方案（把补光结果的 DQT/SOF/DHT/SOS 拼回原 APP 段之后）。

### 第四步——若要更彻底的方案

回到 `docs/FILLLIGHT.md` 的 GL/YUV 评估。**已证伪的**：
- `libBokehPre.so` 恒等钩子只命中 `processMaskBuffer`（3 次），`processYUVBuffer` / `processTextureByMask` 从未触发 → 只管蒙版；
- `libapsyuv.so` 全是 libyuv 导出符号，各模式共用，挂上去违反「不影响其它模式」硬约束。

---

## 6. 硬约束（用户反复强调，不可破）

> **不得影响其它模式的成片效果。**

落地时守住四条：
1. **模式白名单**：只对人像模式生效，不靠「有没有人脸」这种间接条件；
2. **恒等直通**：未命中原字节原样返回，不做「算完再乘 1」；
3. **单一总开关**：设置关掉时原生侧连参数都不读；
4. **回归口径**：开/关两态逐模式拍对照，比亮度直方图与关键区域像素，非人像模式要求**完全一致**。

---

## 7. 关键命令与路径速查

```bash
# 设备
adb devices                                  # 95c2d261
adb shell su -c "id"                         # uid=0 才能读 /data

# 插件
adb shell su -c "find /data -name 'plugin-cloud_fill_light*'"
adb shell su -c "cp /data/user/0/com.oplus.aiunit/files/Plugin/185618458/1014/*.apk /sdcard/Download/ffplugin.apk"
adb pull /sdcard/Download/ffplugin.apk tmp/plugin/ffplugin.apk

# 反汇编插件（本轮用它确认了所有 key）
cd tmp/plugin && mkdir -p x && cd x && unzip -o ../ffplugin.apk
"C:/Users/Mr-DCP/AppData/Local/Android/Sdk/build-tools/36.0.0/dexdump.exe" -d classes.dex > out/plugin.txt
# 关键位置：out/plugin.txt 里搜 "custom::custom::filllight_method"（131a9c 行）

# 相机 SDK 反汇编（已就绪，勿重复生成）
work/cam352/txt/classes31.txt        # FramePackage / ParamPackage / base.a / base.k / base.m
work/cam352/txt/classes.txt          # androidx.concurrent.futures.a（+ 号字符串拼接）
```

### SDK 混淆名 → 真名（`source_file_idx` 反查得到）

| 混淆 | 真身 | 关键成员 |
|---|---|---|
| `com.oplus.aiunit.core.base.a` | `AIContext` | `createInputSlot()` / `createOutputSlot()` / `process(FramePackage)` / `applyFrameUnit(int)` / `applyFramePackage()` |
| `com.oplus.aiunit.core.base.k` | `FrameInputSlot` | `h(Bitmap,Boolean)->int`、`i(String,String)->void`（**加 `custom::` 前缀**）、字段 `d:ParamPackage` |
| `com.oplus.aiunit.core.base.l` | `FrameOutputSlot` | 公开字段 `c:HashMap`、`d:String`、`e:FramePackage`；方法 `h(FrameUnit)` |
| `com.oplus.aiunit.core.base.m` | 槽父类 | 字段 `a:AIContext`、`b:CopyOnWriteArrayList` |
| `com.oplus.aiunit.core.FramePackage` | 同名 | `getParamStr` / `getParamInt` / `getParamPackage` / `setParam` / `mergeParam` / `addShareMemory` / `removeShareMemory` / `getFrameUnit` / `getErrorCode` |
| `com.oplus.aiunit.core.ParamPackage` | 同名 | 字段 `mPackageInfo:Map`、`mExtra:Bundle`；`getParamStr`（**不加前缀**，命中不了返回 `""`）/ `setParam` / `getParamInt` / `mergeParam` |

---

## 8. 一句话给下一个人

> 通道是通的，插件被拉起过、返回过 `kErrorNone`。
> 卡在「`methodType` 空」——先确认参数有没有真的进 `ParamPackage`（第 5 节第一步的日志已经写好在代码里，只差编译进去）。
> 同时把 `timeoutValue` / `needGainmap` / `asyncPollInterval` 从 String 改成 int，这很可能就是 `cost 0 ms` 的原因。
> 拿到图之后别忘了：`FormatConverter` 到不了成片，要去 `picturestore.CameraPicture.i:[B` / `lin/r.Z`。
