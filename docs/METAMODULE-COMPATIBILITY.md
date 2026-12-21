# 四类元模块兼容与热更新说明

本文记录 `ricoh_pop_x9u` 对 Mountify、NoMount / NoMount Suite、Hybrid Mount 和 OverlayFS 的支持方式、归属边界及安装/卸载约束。实现依据为 `G:\OmniCam-Opus-X9U\analysis\DIFF_REPORT.md`，本仓库落地代码位于 `module/metamodule.sh`、`module/post-fs-data.sh`、`module/post-mount.sh`、`module/apply-now.sh` 和 `module/uninstall_full.sh`。

> 当前只完成脚本静态检查和离线模拟验证，**尚未在四类元模块环境中逐项做真机验证**。

## 元模块安装互斥

Mountify、NoMount / NoMount Suite、Hybrid Mount 和 OverlayFS 是互斥的系统级元模块，**同一台设备不能同时启用两个**。测试下一种元模块前，必须先通过 KernelSU 管理器或其标准命令卸载当前元模块，并确认旧模块已经退出；不能把新元模块直接叠装到现有元模块上。

`ksud module uninstall <模块 ID>` 返回成功、模块列表出现 `remove=true`，只表示卸载请求已被接受。已经建立的覆盖层可能继续留在当前启动会话中，不能据此安装下一种元模块。切换时应先完成一次正常启动；X8U 的正常启动会使临时 Root 失效，需要重新取得 Root 后再安装下一种元模块。X8U 的软重启不会重新执行 `post-fs-data`，不能代替完整切换流程；本模块和测试脚本也不会自动硬重启设备。

卸载当前元模块后，至少核对以下状态再安装下一种：

- 模块列表不再存在活动的旧元模块，或旧模块已为 `enabled=false` 且 `remove=true`；
- `/data/adb/metamodule` 不再指向旧元模块；
- `/proc/self/mountinfo` 中不再残留旧元模块为本模块建立的覆盖层。

严禁为了让切换“立即生效”而手动删除元模块目录、改写 `metamodule` 指针，或整体卸载 `/odm/lib64` 等共享挂载点；这些操作会破坏其它模块共用的文件视图。

## 1. 识别规则

`metamodule_init()` 先读取 `/data/adb/metamodule`。该路径通常是活动元模块的目录或链接；如果它缺失、失效或不是目录，才扫描 `/data/adb/modules/*/module.prop`，要求模块未禁用、未标记删除且 `metamodule=1` 或 `metamodule=true`。

识别结果分为四类：

| 类型 | 识别目标 | 本模块采用的方式 |
|---|---|---|
| Mountify | 模块 ID、名称或路径包含 `mountify` | 保留逐文件、逐目录 bind，不把挂载交给另一层重写 |
| NoMount | `meta-nomount`、`nomount`、NoMount Suite | 优先生成真实运行期树，再用 `nm rule add/del/list`；规则不可用或失败时才回退逐文件 bind |
| Hybrid Mount | `meta-hybrid_mount` 或等价名称 | 元模块正常接管；漏挂或标签错误时，只对此目标逐文件回退 |
| OverlayFS | `meta-overlayfs`、`overlayfs` | 静态内容由元模块接管；运行期生成且未被镜像覆盖的目标由 `post-mount.sh` 逐文件回退 |

NoMount 客户端同时兼容 `nm version` 与 `nm v`。不能仅因为其中一个子命令不存在，就把整套客户端判为不可用。

## 2. Mountify

Mountify 与另外三类部署方式不同，本模块继续使用原来的逐文件/逐目录 bind。原因是要精确控制每个库和配置最后来自哪份 payload，并在刷入更新后按目标重绑，避免整目录覆盖把其它模块注入的文件一并隐藏。

写入后会同时校验：

1. 目标与 payload 的文件大小、内容一致。
2. 目标 SELinux 类型符合目标路径要求。

校验失败时只撤销本次写入或本次新增绑定，不能把错误内容留在目标位置。

## 3. NoMount / NoMount Suite

NoMount 使用 VFS 规则，目标不一定出现在 `mountinfo` 中。因此不能只看挂载表，也不能直接对带规则的目标执行删除。

当前流程如下：

1. `post-fs-data.sh` 在模块目录生成 `system/odm`、`system/vendor` 运行期树。
2. 对每个目标先查询 `nm rule list`。
3. 只有来源明确属于本模块的**无作用域普通规则**才尝试清理并替换。
4. 注册规则后按真实内容和 SELinux 标签验证。
5. 命令返回成功但验证失败时，先删除仍指向本模块的规则，再考虑逐文件 bind 回退，避免两层同时存在。

规则列表中的不同后缀必须分别处理：

- `(public)`：普通规则，可按来源归属判断。
- `[UID:]`、`[SCOPE:]`：只对特定用户或进程范围生效，可能属于其它使用方，不当作本模块可清理规则。
- `[DENY:]`：显式拒绝规则，不能误删。
- `whiteout`、`virtual dir`：不是普通文件映射，不按普通文件规则清理。

规则来源必须位于当前模块目录或本模块状态目录内。来源属于其它模块时保留并报错，不用 bind 强行盖住。

## 4. Hybrid Mount 与 OverlayFS

Hybrid Mount 和 OverlayFS 正常由元模块处理模块树。本模块仍生成真实文件树，但只在元模块漏挂、内容不一致或标签错误时对具体目标执行逐文件回退。

OverlayFS 有一个固定边界：如果元模块在安装阶段把模块目录迁移进静态镜像，它看不到开机后才由 `post-fs-data.sh` 生成的 `system/odm`、`system/vendor` 文件。因此这类运行期文件通常仍需要在 `post-mount.sh` 阶段由本模块确认并逐文件回退，不能假定重新刷入后静态镜像就会包含它们。

Hybrid Mount 的官方热操作有明确边界：

- `hybrid-mount runtime unload ricoh_pop_x9u` 可以即时撤销本模块由 Hybrid VFS 后端持有的规则。
- 如果本模块走 Hybrid 的 Magic Mount 或 Overlay 后端，官方命令会返回“module has active Magic/Overlay ownership; reboot required”。这类挂载不能只拆本模块而不重建其它模块共用的挂载。
- 卸载脚本会调用官方接口并检查结果。VFS 模式可热卸载；Magic/Overlay 模式会保留模块源和状态、返回失败，不能假报完成，也不会为卸载本模块去拆整个 `/odm`。

因此在 X8U 的“禁止硬重启”约束下，若要完整热卸载，Hybrid Mount 应为这个模块选择 VFS 后端；Magic/Overlay 后端的无重启卸载受 Hybrid Mount 上游限制。Mountify、NoMount 和本模块在 OverlayFS 上的运行期逐文件回退没有这一限制。

### 运行期树标记

`post-fs-data.sh` 只递归重建带 `.omnicam-generated-system` 标记的树。若同名树非空但没有该标记，则视为以后可能打包的静态文件并拒绝覆盖。这样可以安全处理元模块切换：从元模块环境切回 Mountify 时只清理本模块生成了标记的目录。

### 自建目标指纹

当 `/odm/*` 或 `/vendor/*` 下的目标在原厂树中不存在时，逐文件 bind 不能凭空建立目标。函数会：

1. 仅在父目录已存在时把 payload 复制成 overlay 上层真实文件。
2. 校验内容与 SELinux 标签。
3. 将绝对路径和当前 MD5 写入 `/data/adb/omnicam_opus/meta-created-targets`。
4. 记录失败则立即删除刚建的文件，避免留下卸载脚本无法追踪的目标。

这份清单不是“删除列表”，只是卸载时的候选名单。删除前必须同时满足：

- 路径位于 `/odm/*` 或 `/vendor/*`；
- 不是分区根、共享 `lib64` 根、符号链接或含 `..` 的路径；
- 目标当前没有被挂载；
- NoMount 环境下目标已没有任何规则；
- 当前 MD5 与记录完全一致。

任一条不满足就保留。这样可以避免删掉之后恢复的原厂文件或第三方修改。

## 5. 卸载顺序与共享挂载边界

完整卸载按以下顺序执行：

1. 初始化元模块类型。
2. 删除来源明确属于本模块的 NoMount 普通规则。
3. 两轮解除来源确认属于本模块的逐文件/逐目录 bind。
4. 调用活动元模块的官方卸载能力：Hybrid VFS 执行 `runtime unload`，OverlayFS 调用 `metauninstall.sh` 从内容镜像移除本模块。
5. 官方释放成功后，再按指纹清理自建 overlay 目标。

自建目标清理必须放在解绑和 Hybrid VFS 卸载之后。如果先清理，VFS 映射或逐文件 bind 仍在时会检查到错误的对象，清单随后却被删除，真实上层文件就会永久遗留。Hybrid Magic/Overlay 拒绝热卸载时会跳过这一步，保留指纹清单。

NoMount 客户端不可读、规则删除失败、逐文件解绑失败、自建目标仍在挂载或官方元模块卸载接口失败时，完整卸载会保留 `/data/adb/omnicam_opus`、指纹清单和模块源并返回非零。这样重试不会丢掉清理所需信息，也不会留下指向已删除 inode 的规则或挂载。

无论 Mountify、Hybrid Mount 还是 OverlayFS，都**不会整体卸载** `/odm`、`/odm/lib64`、`/vendor` 或 `/vendor/lib64`。这些挂载点可能同时托着其它模块的文件，整块卸载会把无关模块一并撤掉。卸载只处理来源可确认属于本模块的目标，以及带指纹记录的自建普通文件。

## 6. X9U 与 X8U 的 Root 约束

| 设备 | Root 状态 | 硬重启影响 | 本模块策略 |
|---|---|---|---|
| X9U / PMA110 | 永久 Root，已解锁 BL | Root 不会丢失 | 仍不强制重启，使用同一套原位热更新 |
| X8U / PKJ110 | 临时 Root，未解锁 BL | 会丢失 Root 和模块启动环境 | 禁止把硬重启作为恢复手段，只允许热更新或软重启恢复用户态 |

软重启例如 `stop; start` 只重启用户态，不会重新执行 init 的 `post-fs-data` 阶段。因此软重启不会丢临时 Root，但也不能替代绑定重放。

## 7. 统一热更新流程

`customize.sh`、模块卡片的 `action.sh` 和手动执行的 `apply-now.sh` 使用同一顺序：

1. 安装包已把新文件复制到 `/data/adb/modules/ricoh_pop_x9u`。
2. 停止相机、相册、`monopan_helper` 与 `vendor.camera-provider`。
3. 进入 init 所在的全局挂载命名空间。
4. 完整运行 `post-fs-data.sh`。
5. 完整运行 `post-mount.sh`。
6. 逐目标校验内容与 SELinux 标签，并检查运行期树及对应的原厂版本约束。
7. 只有全部成功才恢复 provider。

安装脚本成功运行 `apply-now.sh` 后还会运行 `service.sh`。失败时返回非零并保持相机及 provider 关闭，不能继续打开相机掩盖半生效状态。

`--check` 是只读检查，不重建挂载，也不停止或启动服务。

### init 挂载命名空间探针

普通 Root Shell 不一定与 PID 1 共用挂载命名空间。只在当前 Shell 中 bind，看起来命令成功，实际相机进程可能看不到。

`namespace.sh` 的处理顺序为：

1. 比较 `/proc/self/ns/mnt` 与 `/proc/1/ns/mnt`；相同才直接执行。
2. KernelSU 环境用 `ksud debug su -g` 运行真实探针，确认输出的命名空间与 PID 1 完全相同，才把命令交给它。
3. 再尝试 `nsenter -t 1 -m`，并先验证可进入。
4. 无法证明进入 init 命名空间时明确失败。

这保证 X8U 临时 Root 可以在不硬重启的情况下重放挂载，同时避免把局部挂载误报成全局生效。

## 8. 日志与验证命令

主要日志：

- `/data/adb/modules/ricoh_pop_x9u/bind.log`：设备识别、运行期树、自建目标及清理记录。
- `/data/adb/modules/ricoh_pop_x9u/mount.log`：元模块接管、漏挂回退、库及配置校验。
- `/data/adb/modules/ricoh_pop_x9u/install.log`：APK 安装与热更新结果。

常用命令：

```sh
su -c 'sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh --check'
su -c 'sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh'
su -c 'sh /data/adb/modules/ricoh_pop_x9u/action.sh --check'
```

离线回归：

```sh
bash -n module/*.sh
bash tools/test_metamodule.sh
```

离线测试覆盖四类元模块识别、指针失效回退、NoMount 两种版本命令、规则作用域区分、运行期树标记、单分区遍历、标签匹配、自建目标指纹清理和严格模式返回码。真机验证还应逐个覆盖：冷启动后的归属、热更新后的真实内容与标签、卸载后其它模块文件是否保留，以及 X8U 全程不硬重启。
