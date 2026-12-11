# X9U 相册调色盘独立配方调研与回退记录

## 背景

- 目标：把 X9U（PMA110，ColorOS 17.0.2.300）官方相册调色盘里的“独立配方层”
  `PaletteColorTable` 迁移到 PKJ110（X8 Ultra）模块上。
- 此前 3.6.13 已经完成色条层 `PaletteSeekbarColorTable` 的迁移，效果可用。
- 本次调研发现，X9U 的独立配方层在 PKJ110 当前相册路径上几乎不生效，视觉上
  与原来的 X10 移植版没有明显差别，因此先回退，保留资料备以后再做。

## 已完成的调研

### X9U 固件与 SDK 拆解

- 固件：`G:\ColorOS PMA110_17.0.2.300(CN01).zip`
- 抽取方式：`tools/dump_payload_partition.py`
  - 依赖 `payload_dumper` 的 `update_metadata_pb2`
  - 需要处理 BE 头部、REPLACE_BROTLI、REPLACE_ZSTD、IMGDIFF 等 op
  - 实测 IMGDIFF 只有 1 个 op，约 2MB，用零占位即可继续，不影响 SDK jar 区域
- 抽出的分区：
  - `my_product` ≈ 1.5GB
  - `product` ≈ 1.7GB
- X9U SDK jar 位置：
  - `my_product/product_overlay/framework/com.oplus.camera.unit.sdk.jar`
  - 已复制到 `G:\tmp\x9u_ipsdk.jar`
  - baksmali 输出：`G:\tmp\x9u_ipsdk_smali`
- PKJ110 设备侧 SDK 也已抓取：
  - `G:\tmp\pkj110_ipsdk.jar`
  - baksmali 输出：`G:\tmp\pkj110_ipsdk_smali`

### X9U 独立配方提取

- 关键类：
  `com.oplus.ocs.camera.ipusdk.processunit.filter.palette.PaletteColorTable`
- 写了专用解析脚本 `tools/x9u-palette/parse_palette.py`
- 提取结果：`tools/x9u-palette/x9u_palette_recipes.json`
- 共 124 个键，其中 13 个目标键是真实配方，不是 `PLACEHOLDER`：
  - `kodak.cube.rgb.bin`
  - `morandi.cube.rgb.bin`
  - `cyberpunk-kitsch-3.1.CUBE.rgb.bin`
  - `tone-of-light.cube.rgb.bin`
  - `jzk-movie.cube.rgb.bin`
  - `mountains.cube.rgb.bin`
  - `island.cube.rgb.bin`
  - `city.cube.rgb.bin`
  - `vivid-warm.cube.rgb.bin`
  - `oplus-black-gold.cube.rgb.bin`
  - `oplus-cyberpunk.cube.rgb.bin`
  - `oplus-nightcity.cube.rgb.bin`
  - `oplus-yellow-blue.cube.rgb.bin`
- 其余大多是 `PLACEHOLDER`，说明 X9U 官方固件里也有大量色卡层没有真正配置。

### 解析脚本踩过的坑

下次如果继续做，直接注意这些，能省很多时间：

- `array_data` 的标签要带 `array_` 前缀，否则 `fill-array-data` 会找不到。
- `const` 行尾可能带注释，解析时不能假设行尾干净。
- `const-string` 是配方键的唯一来源，不能靠数组下标推断。
- `invoke-direct/range` 和 `move-object` 都要处理，否则寄存器模拟会断。
- `PaletteColorRow` 的四段构造签名是：
  `([I[FI[I[FI[I[FI[I[FI)V`
- simple 行还存在 `([I[I)V` 这种只有颜色的两段签名。
- `PLACEHOLDER_RECIPE` 不能按字符串或 equals 判断，要用对象 identity 判断。
- 有些段的 `positions` 是空数组，这是合法的，不要当成异常。

## 3.6.14 的实现尝试

- 版本号曾临时改到 `Opus 3.6.14` / `versionCode 686`。
- 曾新增 `X9uPaletteRecipes.java`，把 13 个键的配方硬编码进去。
- 曾在 `GalleryFilters.hookPaletteTables` 的 `PaletteColorTable` 分支里做替换。
- 曾加诊断日志：
  - `palette query: <key> -> <状态>`
  - `X9U palette recipe applied: <key>`
- 曾通过总开关 `persist.omnicam.x9upalette` 控制开关，默认开启。
- 曾打包并真机安装：
  - `module/omnicam-opus-stable-3.6.14.zip`
  - `module/omnicam-muse-Opus-3.6.14.apk`

## 真机结论

- 相册进程重启后钩子确实生效，诊断日志也正常打印。
- 日志里实际出现的 palette query 只有：
  - `default`
  - `fuji-proNegHi.bin`
  - `fuji-eterna-v2.cube.rgb.bin`
  - `portra400_normal.bin`
- `vivid-warm.cube.rgb.bin` 等 X9U 独立配方键没有被相册调用。
- 因此界面上看到的仍然是原来 X10 移植那套表现，新配方层没有机会生效。
- 用户确认调色盘整体与原来的 X10 移植版“没太多差别”。

## 结论与处理

- X9U 独立配方层在当前 PKJ110 相册路径上不可达，迁移价值不高。
- 3.6.14 的源码改动已回退，版本回到 3.6.13 稳定基线。
- 配方数据、解析脚本、参考实现已保留在：
  - `tools/x9u-palette/parse_palette.py`
  - `tools/x9u-palette/x9u_palette_recipes.json`
  - `tools/x9u-palette/X9uPaletteRecipes.java`
- `tools/x9u-palette/X9uPaletteRecipes.java` 只是参考实现，不在编译路径里。

## 下次如果要继续做

1. 先确认相册是否会真的调用 `PaletteColorTable.get(<目标键>)`。
2. 如果不会，优先查 `ColorPaletteEditSection`、`FilterVM`、`jib`、`e5x`、
   `f5x` 的实际链路，不要先继续塞配方数据。
3. 如果会调用，再把 `X9uPaletteRecipes.java` 放回
   `app/src/main/java/local/jiege/hook/palette/`，
   并在 `GalleryFilters.hookPaletteTables` 的 `PaletteColorTable` 分支接入。
4. 保留现有开关设计：
   - `persist.omnicam.x9upalette=1` 开
   - `persist.omnicam.x9upalette=0` 关
5. 依旧只对本机存在对应 LUT 的滤镜做替换。
6. 上真机前先打开诊断日志，确认键名与查询状态，再判断是否命中。

## 相关文件

- `docs/X9U-COLOROS-17.0.2.300-ANALYSIS.md`
- `tools/dump_payload_partition.py`
- `tools/ui_parse.py`
- `tools/x9u-palette/parse_palette.py`
- `tools/x9u-palette/x9u_palette_recipes.json`
- `tools/x9u-palette/X9uPaletteRecipes.java`
