# 渲染清单 / 透明根因 / 资源修复 报告

> 范围：`craftengine/create/configuration/blocks` 下全部 CE 方块（161 件）。
> 对照基准：`create-1.21.1-6.0.10.jar` 内 `assets/create/models/block/**`（已解包到 `build/upm/`）。
> 关联代码：`rotation/display/{CasingDisplay,SpinLayerDisplay,CasingPose,SpinLayerTicker}.kt`、
> `placement/BlockPlacement.kt`、`model/TrackerRegistry.kt`。
> **本报告未改动任何 Kotlin / `extract_spin_model.py`（另一子代理负责），也未做破坏性资源改动（见 §4）。**

---

## 0. 结论速览（TL;DR）

1. 46 件"工作方块/动力件"是 `transparent: true` 的 CE 方块：方块本身无模型，画面 100% 由展示实体绘制
   （`CasingDisplay` 静态外壳 + `SpinLayerDisplay` 旋转层，或 `BetterModel`）。
2. **现有资源包里"存在的"模型与贴图全部完整**：与上游 1610 个同名模型逐一 diff，仅 2 个 3D 物品图标有
   无害的贴图槽内联差异；全包 0 个贴图 404、0 个模型缺面/截断。
3. **透明/缺轴的真因不是资源坏，而是"缺失的动件几何"**：Create 用「静态机身模型 + 若干独立 partial
   动件模型（由 BER 渲染）」拼出整台机器；本管线只导入了静态机身（做外壳）和一根 `_spin.json`。很多件的
   `_spin` 骨骼里**_只有一根通用 `Axis`_**，真正的手/扇叶/压头/锯片/内磨盘/绳/磁头没有进 `_spin.json`，
   于是机身（常是开口框架/罩壳/笼）里就是"空的" → **只看到框架、内部/面缺失；轴/半轴不显示**。
4. 这是把件加入 `TAKEOVER_CE_IDS`（跳过 BM tracker）后，`_spin.json` 未同步补全几何导致的**回归**：
   原来 BM 出整模，现在只出 `_spin.json` 里那点东西。**属模型/旋转层侧（Kotlin/`extract_spin_model.py`）
   修复范围**，逐件规格见 §5。
5. 资源包里**没有可安全"纯资源"修复的缺陷**：把上游动件子模型直接塞进外壳模型会让整模底面沉到地面以下
   （坐标系原点不同），`tools/check_ce_config.py` 立即 FAIL（见 §4 实测证据），故**未做此类合并，已回退**。
6. 验证：`tools/validate_pack.py` 0 失败、`tools/check_ce_config.py` 0 失败、`tools/check_placed_visuals.py`
   0 缺失（均在本轮核验，见 §6）。

---

## 1. 渲染框架（先明确"谁在画"）

| 来源 | 触发条件 | 画什么 | 代码 |
| --- | --- | --- | --- |
| **CE 原生方块模型** | `state.model.path` / `states.appearances` 有模型 | 整块（多为 `create:block/<id>` → 原版 `cube_all` 等模板） | CE |
| **静态外壳 CasingDisplay** | 放置时 `spawnCasing` 成功解析姿态且取到外壳物品 | 一个不动的 `ItemDisplay`，模型来自 `<id>_casing`（或本体 item）物品的 `model.path` | `placement/BlockPlacement.kt` + `rotation/display/CasingDisplay.kt` |
| **旋转层 SpinLayer** | `ceId ∈ TAKEOVER_CE_IDS` 且开关允许 | 一个 `ItemDisplay`，模型 = `create:block/<id>_spin`（由 `tools/extract_spin_model.py` 从 bbmodel `_spin` 骨骼提取），按 clip 旋转 | `rotation/display/SpinLayerTicker.kt` / `SpinLayerDisplay.kt` |
| **BetterModel** | `ceId ∉ TAKEOVER_CE_IDS` 的传动件 | BM tracker 渲染 `models/create_<ceId>.bbmodel`（只含动件骨骼） | `model/TrackerRegistry.kt` |

关键事实（决定透明成因）：
- `TAKEOVER_CE_IDS` 共 **38** 件 → `TrackerRegistry.spawnNow` **不再给它们建 BM tracker**，唯一动件来源就是
  `<id>_spin.json`。若 `_spin.json` 缺几何，动件就彻底没了（不是"双模型"，是"都没了"）。
- `SPIN_TAKEOVER_NEEDS_CASING` 里的件会同时生成外壳；未列的接管件（cogwheel/shaft/hand_crank/gantry_shaft/
  turntable 等）本身 `_spin.json` 就是完整模型，不生成外壳。
- 其余 8 件（gearbox、elevator_pulley、rope_pulley、hose_pulley、mechanical_piston、sticky_mechanical_piston、
  speedometer、stressometer）仍是 **BetterModel**，但也由 `spawnCasing` 生成静态外壳。

---

## 2. 全量方块清单

### 2.1 动力/工作方块（46 件，`transparent: true`，"每件怎么渲染、缺什么"）

> 「动件容器」列：接管件= `_spin.json` 元素数；BM 件= bbmodel 元素数。
> 「缺件/备注」列：与上游同目录对照后，**我们资源包里缺失、或 `_spin`/bbmodel 未覆盖**的几何。

| CE 方块 id | 渲染来源 | 外壳模型(model.path) | 动件容器 | 缺件 / 备注 |
| --- | --- | --- | --- | --- |
| `create:adjustable_chain_gearshift` | 旋转层 SpinLayer | `create:block/adjustable_chain_gearshift_single` | 1 el | —（机身完整，主轴自转） |
| `create:andesite_encased_cogwheel` | 旋转层 SpinLayer | `create:block/andesite_encased_cogwheel` | 7 el | — |
| `create:andesite_encased_large_cogwheel` | 旋转层 SpinLayer | `create:block/andesite_encased_large_cogwheel` | 16 el | — |
| `create:andesite_encased_shaft` | 旋转层 SpinLayer | `create:block/encased_shaft/block_andesite` | 1 el | — |
| `create:brass_encased_cogwheel` | 旋转层 SpinLayer | `create:block/brass_encased_cogwheel` | 7 el | — |
| `create:brass_encased_large_cogwheel` | 旋转层 SpinLayer | `create:block/brass_encased_large_cogwheel` | 16 el | — |
| `create:brass_encased_shaft` | 旋转层 SpinLayer | `create:block/encased_shaft/block_brass` | 1 el | — |
| `create:clockwork_bearing` | 旋转层 SpinLayer | `create:block/clockwork_bearing` | 1 el | 顶板由 `clockwork_bearing_static.json` 静态层（Top）覆盖，OK |
| `create:clutch` | 旋转层 SpinLayer | `create:block/clutch/block` | 2 el | — |
| `create:cogwheel` | 旋转层 SpinLayer | （无，`_spin` 即整模） | 7 el | — |
| `create:creative_motor` | 旋转层 SpinLayer | `create:block/creative_motor/block` | 1 el | 转轴即 `_spin`，机身完整 |
| `create:crushing_wheel` | 旋转层 SpinLayer | （无） | 34 el | — |
| **`create:deployer`** | 旋转层 SpinLayer | `create:block/deployer/horizontal` | **1 el** | **手 hand_punching/holding/pointing + pole 全缺；`_spin` 只有一根竖直 Axis → 机身是前开口罩壳，前面是空的** |
| **`create:elevator_pulley`** | BetterModel | `create:block/elevator_pulley/block` | **bbmodel 3 el(Axis/BeltL/BeltR)** | **pulley_magnet、rope、rope_coil、rope_half 全缺 → 笼架里没有滑轮绳与磁头** |
| `create:encased_chain_drive` | 旋转层 SpinLayer | `create:block/encased_chain_drive/single` | 1 el | 链轮为静态机身内含，主轴自转 |
| `create:encased_fan` | 旋转层 SpinLayer | `create:block/encased_fan/block` | 3 el | propeller(=spin 内 `Fan`) 已覆盖 |
| `create:flywheel` | 旋转层 SpinLayer | （无） | 26 el | — |
| `create:gantry_shaft` | 旋转层 SpinLayer | （无） | 4 el | — |
| **`create:gearbox`** | BetterModel | `create:block/gearbox/block` | bbmodel 4 el(Axis×4) | 4 半轴在 bbmodel 的 spin_east/west/north/south；body 无轴。若运行期不显示 → BM 渲染问题 |
| `create:gearshift` | 旋转层 SpinLayer | `create:block/gearshift/block` | 2 el | — |
| `create:hand_crank` | 旋转层 SpinLayer | （无） | 5 el | — |
| **`create:hose_pulley`** | BetterModel | `create:block/hose_pulley/block` | **bbmodel 2 el(Axis/Hose)** | **hose_coil、pulley_magnet、rope、rope_half、rope_half_magnet 全缺** |
| `create:large_cogwheel` | 旋转层 SpinLayer | （无） | 16 el | — |
| `create:large_water_wheel` | 旋转层 SpinLayer | （无） | 82 el | — |
| `create:mechanical_bearing` | 旋转层 SpinLayer | `create:block/mechanical_bearing` | 1 el | 顶板 `mechanical_bearing_static.json`(Top) 覆盖 |
| `create:mechanical_crafter` | 旋转层 SpinLayer | `create:block/mechanical_crafter/block` | 6 el | 内部齿轮；箱体/箭头(lid/arrow)动件未单独画 |
| `create:mechanical_drill` | 旋转层 SpinLayer | `create:block/mechanical_drill/block` | 10 el | head(=spin 内 Core/Bits) 已覆盖 |
| `create:mechanical_mixer` | 旋转层 SpinLayer | `create:block/mechanical_mixer/block` | 3 el | head(=spin 内 MixerCenter/丝) 已覆盖；**支撑 pole 缺** |
| **`create:mechanical_press`** | 旋转层 SpinLayer | `create:block/mechanical_press/block` | **1 el** | **head(压头) 缺；`_spin` 只有 Axis → 机身芯空，压头不见** |
| `create:mechanical_piston` | BetterModel | `create:block/mechanical_piston/normal/block` | bbmodel 3 el(Axis/Rod/PistonHead) | 杆+头在 bbmodel，基本完整 |
| `create:mechanical_pump` | 旋转层 SpinLayer | `create:block/mechanical_pump/block` | 8 el | cog(=spin 内 8 段) 已覆盖 |
| **`create:mechanical_roller`** | 旋转层 SpinLayer | `create:block/mechanical_roller/block`（=实体立方壳） | 8 el(Drums) | **frame(静态框架/滑道/笼) 缺**；wheel=spin 8 Drums 已覆盖 |
| **`create:mechanical_saw`** | 旋转层 SpinLayer | `create:block/mechanical_saw/item` | **1 el** | **锯片盘 blade_horizontal/vertical_* 缺；casing 里只有一张扁平 Blade（不转）** |
| `create:metal_girder_encased_shaft` | 旋转层 SpinLayer | `create:block/metal_girder_encased_shaft/block` | 1 el | — |
| `create:millstone` | 旋转层 SpinLayer | `create:block/millstone/block` | 6 el | inner(=spin 内 Gear5-7/Axis) 已覆盖 |
| **`create:rope_pulley`** | BetterModel | `create:block/rope_pulley/block` | **bbmodel 2 el(Axis/Rope)** | **rope_coil、rope_half、rope_half_magnet、pulley_magnet 缺** |
| **`create:rotation_speed_controller`** | 旋转层 SpinLayer | `create:block/rotation_speed_controller/block` | **1 el** | **bracket(静态四角支架) 缺；`_spin` 只有 Axis** |
| `create:sequenced_gearshift` | 旋转层 SpinLayer | `create:block/sequenced_gearshift/idle` | 2 el | — |
| `create:shaft` | 旋转层 SpinLayer | （无） | 1 el | — |
| `create:speedometer` | BetterModel | `create:block/gauge/base` | bbmodel 9 el | dial/indicator + needle_pos/neg 在 bbmodel；表盘+指针齐 |
| `create:sticky_mechanical_piston` | BetterModel | `create:block/mechanical_piston/sticky/block` | bbmodel 3 el | 同上 |
| `create:stressometer` | BetterModel | `create:block/gauge/base` | bbmodel 9 el | 同上 |
| `create:turntable` | 旋转层 SpinLayer | （无） | 2 el | Axis+GearCaseInner；转盘面由机身表现 |
| `create:water_wheel` | 旋转层 SpinLayer | （无） | 74 el | — |
| **`create:weighted_ejector`** | 旋转层 SpinLayer | `create:block/weighted_ejector/block` | **1 el** | **top(投射臂) 缺；`_spin` 只有 Axis** |
| `create:windmill_bearing` | 旋转层 SpinLayer | `create:block/windmill_bearing` | 1 el | 顶板 `windmill_bearing_static.json`(Top) 覆盖 |

> 加粗行 = 用户截图/反馈的主要透明/缺轴对象，均在上表"缺件"列给出实证。

### 2.2 静态方块（110 件，CE 原生方块模型，无透明问题）

这些是建材/矿石/切割块，`state.model.path` 指向 `create:block/<id>`（多为继承原版 `cube_all`/`cube_column`），
由 CE 直接当普通方块渲染，**不经过任何展示实体、不存在透明问题**。逐件列出：

```
andesite_alloy_block, andesite_casing, asurine, brass_block, brass_casing, copper_casing,
copper_shingles, copper_tiles, crimsite, cut_andesite, cut_andesite_bricks, cut_asurine,
cut_asurine_bricks, cut_calcite, cut_calcite_bricks, cut_crimsite, cut_crimsite_bricks,
cut_deepslate, cut_deepslate_bricks, cut_diorite, cut_diorite_bricks, cut_dripstone,
cut_dripstone_bricks, cut_granite, cut_granite_bricks, cut_limestone, cut_limestone_bricks,
cut_ochrum, cut_ochrum_bricks, cut_scorchia, cut_scorchia_bricks, cut_scoria, cut_scoria_bricks,
cut_tuff, cut_tuff_bricks, cut_veridium, cut_veridium_bricks, deepslate_zinc_ore, experience_block,
exposed_copper_shingles, exposed_copper_tiles, industrial_iron_block, layered_andesite, layered_asurine,
layered_calcite, layered_crimsite, layered_deepslate, layered_diorite, layered_dripstone, layered_granite,
layered_limestone, layered_ochrum, layered_scorchia, layered_scoria, layered_tuff, layered_veridium,
limestone, ochrum, oxidized_copper_shingles, oxidized_copper_tiles, polished_cut_andesite,
polished_cut_asurine, polished_cut_calcite, polished_cut_crimsite, polished_cut_deepslate,
polished_cut_diorite, polished_cut_dripstone, polished_cut_granite, polished_cut_limestone,
polished_cut_ochrum, polished_cut_scorchia, polished_cut_scoria, polished_cut_tuff, polished_cut_veridium,
railway_casing, raw_zinc_block, refined_radiance_casing, rose_quartz_tiles, scorchia, scoria,
shadow_steel_casing, small_andesite_bricks, small_asurine_bricks, small_calcite_bricks,
small_crimsite_bricks, small_deepslate_bricks, small_diorite_bricks, small_dripstone_bricks,
small_granite_bricks, small_limestone_bricks, small_ochrum_bricks, small_rose_quartz_tiles,
small_scorchia_bricks, small_scoria_bricks, small_tuff_bricks, small_veridium_bricks, veridium,
waxed_copper_shingles, waxed_copper_tiles, waxed_exposed_copper_shingles, waxed_exposed_copper_tiles,
waxed_oxidized_copper_shingles, waxed_oxidized_copper_tiles, waxed_weathered_copper_shingles,
waxed_weathered_copper_tiles, weathered_copper_shingles, weathered_copper_tiles, weathered_iron_block,
zinc_block, zinc_ore
```
（全部前缀 `create:`，共 110 件。）

### 2.3 多状态方块（5 件，CE 原生 `states.appearances`，无透明问题）

`create:bound_cardboard_block`、`create:cardboard_block`、`create:linear_chassis`、
`create:rose_quartz_lamp`、`create:secondary_linear_chassis`
—— 用 `states.appearances.<状态>.model` 定义多套模型，由 CE 原生渲染。

> 汇总：46 + 110 + 5 = **161**，与 `configuration/blocks` 总数一致。

---

## 3. 外壳 / 静态模型完整性核验（透明**不是**资源坏）

对资源包 `models/block/**` 与上游 6.0.10 逐文件比对：

| 核验项 | 结果 | 证据 |
| --- | --- | --- |
| 与上游同名模型数 | 1610 个（我们 1689 个 json，其中 79 个为本管线新增：`_spin.json`、`create_*.json`、`_static.json`、`bearing/item_*` 等） | `build/upm` vs 资源包递归 diff |
| 内容有差异的同名模型 | **仅 2 个**：`bearing/item.json`、`bracket/item.json`，且差异只是贴图槽**内联值 vs 别名**（如 `#side`→`create:block/mechanical_bearing_side`），**元素/面数完全相同** | 同上 |
| 模型"缺面/截断/元素少" | **0 个**（如 deployer/horizontal 4 el/20 面、elevator_pulley/block 12 el/67 面，均与上游一致） | `preview` + diff |
| 贴图 404（全包所有模型引用） | **0 个** | 全 `models/**` 解析 `textures`→png 存在性扫描 |
| `_spin.json` / `_static.json` 几何合法性 | 全部通过 `check_placed_visuals` 的 `geometry_problems`（from/to ∈[-16,32]、uv 跨度≤16、贴图存在） | `tools/check_placed_visuals.py` |
| 32px 贴图配 0..16 uv | **正常**（原版 uv 空间恒为 0..16，映射整张贴图，与像素分辨率无关） | 逐 spin 核对 |
| 贴图 alpha 需 `render_type` | 相关件贴图均为不透明实体色（casing/gearbox/axis 等），**无 alpha 镂空需求** | PNG IHDR + 视觉核对 |

**结论：资源层没有"外壳缺面 / 贴图引用错 / 贴图 404 / alpha 渲染类型错"这类可纯资源修复的缺陷。**

---

## 4. 透明根因清单（逐件证据）与"为何纯资源修不了"

### 4.1 根因分类

**根因 A（主因）——动件几何缺失（partial 子模型没进 `_spin`/bbmodel）：**
Create 的机器 = 静态机身 + 若干**独立 partial 动件模型**（`hand_*`/`propeller`/`head`/`inner`/`blade_*`/
`rope_*`/`pulley_magnet`/`top`/`bracket`…），运行期由 BlockEntityRenderer 组合渲染。本管线：
- 静态机身 → 做成 `_casing` 物品的 `model.path`（完整，见 §3）；
- 动件 → 只导出一根 `_spin.json`。
但很多件的 `_spin.json` **只有一根通用 `Axis`**（见下表右列），真正的动件几何从未导入、也无任何实体渲染它。
于是机身（多为**前开口罩壳/笼架/框架**）内部是"空的"——正是"只看到框架，内部/面缺失；轴不显示"。

**根因 B——BM 件 bbmodel 也不全：** elevator_pulley/rope_pulley/hose_pulley 的 `create_*.bbmodel`
只含 `Axis + Belt/Rope + Hose` 两三段，缺 `pulley_magnet/rope_coil/rope_half` → 笼架里没有滑轮绳/磁头。

**根因 C（潜在）——接管即跳过 BM：** `TAKEOVER_CE_IDS` 收录后 `TrackerRegistry` 不再建 BM tracker，
`_spin.json` 就是唯一动件源；若 `_spin` 缺几何，则"从有到无"。这与根因 A 是同一枚硬币两面。

### 4.2 逐件证据表（`_spin`/bbmodel 里到底有什么）

| CE 方块 | 上游应有动件文件（`build/upm/.../block/<id>/`） | 我们 `_spin.json`/bbmodel 实有元素 | 判定 |
| --- | --- | --- | --- |
| deployer | `hand_punching`(8) `hand_holding`(8) `hand_pointing`(7) `pole`(2) | `_spin` = `Axis` ×1 | **手/杆全缺** ❌ |
| mechanical_press | `head`(7) | `_spin` = `Axis` ×1 | **压头缺** ❌ |
| mechanical_saw | `blade_horizontal_active/inactive/reversed`、`blade_vertical_*` | `_spin` = `Axis` ×1（casing 仅含扁平 Blade 面片） | **锯片盘缺** ❌ |
| weighted_ejector | `top`(9) | `_spin` = `Axis` ×1 | **投射臂缺** ❌ |
| rotation_speed_controller | `bracket`(16) | `_spin` = `Axis` ×1 | **四角支架缺** ❌ |
| mechanical_roller | `frame`(5, 静态框架/滑道/笼)、`wheel`(OBJ) | `_spin` = 8 Drums（=wheel，OK） | **frame 缺** ❌ |
| mechanical_mixer | `head`(3)、`pole`(7) | `_spin` = MixerCenter+丝×2（=head，OK） | **pole 缺** ❌ |
| millstone | `inner`(6) | `_spin` = Gear5/6/7/GearCaseInner/Axis（**=inner，OK**） | 覆盖 ✓ |
| mechanical_drill | `head`(10) | `_spin` = Axle/Core/Bits…（**=head，OK**） | 覆盖 ✓ |
| mechanical_pump | `cog`(8) | `_spin` = 8 段（**=cog，OK**） | 覆盖 ✓ |
| encased_fan | `propeller`(2) | `_spin` = Axis/Shaft/`Fan`（**=propeller，OK**） | 覆盖 ✓ |
| elevator_pulley (BM) | `pulley_magnet`(2) `rope`(2) `rope_coil`(3) `rope_half`(2) | bbmodel = Axis/BeltL/BeltR | **磁头/绳圈缺** ❌ |
| rope_pulley (BM) | `rope_coil`(2) `rope_half`(1) `rope_half_magnet`(3) `pulley_magnet`(3) | bbmodel = Axis/Rope | **磁头/绳圈缺** ❌ |
| hose_pulley (BM) | `hose_coil`(2) `pulley_magnet`(3) `rope`(1) `rope_half`(1) `rope_half_magnet`(3) | bbmodel = Axis/Hose | **磁头/软管圈缺** ❌ |
| gearbox (BM) | body `block`(3)；4 半轴 | bbmodel = Axis×4（spin_east/west/north/south） | 轴在 bbmodel；**若仍不见 → BM tracker 渲染问题**（需在真机 `/mucreate` 诊断 `playerCount`） |
| mechanical_piston / sticky (BM) | `head`/`block` | bbmodel = Axis/Rod/PistonHead | 基本完整 ✓ |
| speedometer / stressometer (BM) | `dial`/`indicator` | bbmodel = Gauge 盘 + needle_pos/neg | 盘+针齐 ✓ |

### 4.3 为什么"把上游静态子模型塞进外壳模型"这种纯资源修复不安全

实测：把 `mechanical_roller/frame.json` 与 `rotation_speed_controller/bracket.json` 的元素直接并入对应
`<id>/block.json`（外壳模型），再跑 `tools/check_ce_config.py`：

```
FAIL [G] create:mechanical_roller/ground 模型底面低于地面 -0.6036 格（minY=-9.657，当前 translation.y=0.5…）
FAIL [G] create:rotation_speed_controller/ground 模型底面低于地面 -0.1250 格（minY=-2.000…）
失败 2
```

原因：这些动件子模型是挂在 BER 动件上的 partial 模型，**自有另一套坐标原点（minY 常为负）**，直接并进外壳
会导致整模底面沉到地面以下、且相对机身错位。**故此类合并已回退，不作为资源修复采纳**；正确做法是在旋转层
（ItemDisplay 局部变换）里带自己的 translation 去摆——属 Kotlin 侧（§5）。

> 结论：**纯资源层没有"安全且正确"的修复点**。修复必须落到 `_spin.json` 的几何补全 / 旋转层摆放 /
> BM 重新出图（Kotlin 与 `extract_spin_model.py` 范围，本任务禁改）。

---

## 5. 待 Kotlin / 模型侧接入项（按件，供"全面移除 BetterModel"输入）

> 说明：`_spin.json` 里现有 `Axis` 元素在本管线的 base 朝向恒为 **Y 轴（6..10 截面、0..16 长）**，运行期由
> clip（`spin` / `spin_x` / `spin_z`）旋转父骨骼摆到实际轴向。下表"轴向"指**几何应有的自转轴**。

### 5.1 需要"补全 `_spin` 几何"（根因 A，动件几何缺）——优先

| CE 方块 | 几何来源（上游文件） | 轴向 | 多轴? | 伸缩/指针? | 备注 |
| --- | --- | --- | --- | --- | --- |
| deployer | `deployer/hand_punching|hand_holding|hand_pointing` + `deployer/pole` | Y（机内竖直轴） | 否 | **手（伸缩+3 姿态）** | 手绕轴转 + 沿轴伸；三态可先取 punching 静态姿态，后续做 clip |
| mechanical_press | `mechanical_press/head` | Y | 否 | **压头沿 Y 上下伸缩** | 头是平移件，非纯旋转；需独立位移通道 |
| mechanical_saw | `mechanical_saw/blade_horizontal_*`（水平） / `blade_vertical_*`（竖直） | 水平件≈Y、竖直件≈水平轴；按朝向二选一 | 否 | 否 | 锯片为薄盘（近似 mesh），方块模型可表达（薄片） |
| weighted_ejector | `weighted_ejector/top` | Y | 否 | 投射臂摆动 | 臂摆动角度随投掷 |
| rotation_speed_controller | `rotation_speed_controller/bracket`（**静态**） | Y（主轴） | 否 | 否 | bracket 是**静态**结构，宜走 `_static` 静态层而非旋转层 |
| mechanical_roller | `mechanical_roller/frame`（**静态**）、wheel 已覆盖 | Y（滚筒轴） | 否 | 否 | frame 静态→静态层；Drums 已在 `_spin` |
| mechanical_mixer | `mechanical_mixer/pole`（支撑，随头上下） | Y | 否 | pole 随 head 升降 | head 已覆盖 |

### 5.2 需要"补全 BM bbmodel / 改回渲染"

| CE 方块 | 几何来源 | 轴向 | 多轴? | 伸缩/指针? | 备注 |
| --- | --- | --- | --- | --- | --- |
| elevator_pulley | `pulley_magnet`+`rope`+`rope_coil`+`rope_half` | Y（滑轮轴） | 否 | **绳收放（沿 Y）** | bbmodel 需补磁头/绳圈，或改接管为 spin |
| rope_pulley | `rope_coil`+`rope_half`+`rope_half_magnet`+`pulley_magnet` | Y | 否 | **绳收放** | 同上 |
| hose_pulley | `hose_coil`+`pulley_magnet`+`rope`+`rope_half`+`rope_half_magnet` | Y | 否 | **软管收放** | 同上 |
| gearbox | 4 半轴（bbmodel 已有 Axis×4） | **±X、±Z 四向水平** | **是（4 半轴）** | 否 | 诊断 BM `playerCount`，确认是否 tracker/可见性问题；如转接管则用 4 个独立 spin 子层 |
| mechanical_piston / sticky | `Rod`+`PistonHead`（bbmodel 已有） | 沿朝向 | 否 | **活塞杆伸缩** | 已基本齐；确认 BM 可见 |
| speedometer / stressometer | `dial`+`indicator`（bbmodel 已有） | 盘面法线轴 | 否 | **指针 needle_pos/neg** | 已齐；确认 BM 可见 + 指针 clip |

### 5.3 已由现有 `_spin` 覆盖、无需新增（仅列出核对结果）

`encased_fan`(Fan)、`millstone`(inner)、`mechanical_drill`(head)、`mechanical_pump`(cog)、`mechanical_mixer`(head)
—— 动件几何已在 `_spin.json` 内，无需补几何（mixer 仍需补 pole，见 5.1）。

### 5.4 需要改 `tools/extract_spin_model.py` 的点（写进报告，禁改）

1. `DEFAULT_MODELS` / 提取逻辑目前对多数件只从 `_spin` 骨骼取到**一根 `Axis`**。应改为**多骨骼合并**：把
   `_spin` 之外属于同一动件的骨骼（如 `hand`、`head`、`blade`、`inner`、`propeller`、`pole`、`top`、`bracket`）
   也并入 `<id>_spin.json`，并保留各自骨骼的世界变换（否则坐标系不统一，见 §4.3 的 minY<0）。
2. 对"平移件"（press head、piston rod、pulley rope、hand 伸缩）需另建 <id>_slide 通道而非塞进旋转模型。
3. 对静态结构（roller frame、RSC bracket、bearing top）应输出到 `<id>_static.json`（已有静态层机制），
   而不是旋转层。

---

## 6. 验证结果（本机，本轮实际执行）

| 工具 | 命令 | 结果 |
| --- | --- | --- |
| 外观资源可解析 | `python tools/check_placed_visuals.py` | **EXIT 0**，"全部放下后外观资源可解析，无缺失"（46 件、接管 38 / BM 8） |
| 资源包校验 | `python tools/validate_pack.py` | **EXIT 0**（仅有既存的 `track/*` 顶点越界 WARN，与本任务无关） |
| CE 配置落地 | `python tools/check_ce_config.py` | **EXIT 0**，`失败 0`（2 条 `chocolate/honey` 既存 WARN） |

> 注：本轮曾尝试把静态子模型并入外壳（roller frame / RSC bracket），`check_ce_config` 立即报 2 个 ground
> 失败（见 §4.3），**已完整回退**，故最终资源包与开始时一致、验证 0 失败。

---

## 7. 已修复项 / 未修复项（诚实汇总）

### 7.1 已修复（file:line）

- **无（资源层无安全可修缺陷）。** 经 §3 全量核验，资源包内**存在的**模型/贴图 100% 完整、与上游一致、
  0 贴图 404；§4.3 证明"静态子模型并入外壳"会破坏地面基准并 FAIL，故回退。

### 7.2 未修复（需其它子代理 / Kotlin / 模型工具，按 §5 执行）

- deployer / mechanical_press / mechanical_saw / weighted_ejector / rotation_speed_controller /
  mechanical_roller / mechanical_mixer：补 `_spin`/`_static` 几何（§5.1）。
- elevator_pulley / rope_pulley / hose_pulley / gearbox / mechanical_piston / speedometer / stressometer：
  BM bbmodel 补全或改接管 + 真机诊断（§5.2）。
- `tools/extract_spin_model.py` 多骨骼合并改造（§5.4）。

### 7.3 给用户的现场核对建议

1. `/mucreate` 对 gearbox/encased_fan/millstone/speedometer 等"轴不显示"的件做 `playerCount` 诊断：
   若 tracker 存活但看不见 → 客户端资源包/渲染；若 `无 tracker` → BM 未创建（回归，需回滚接管或补 spin）。
2. deployer 对准正面看：应看到"罩壳是开口、里面应有一只手"——正对应 §4.2 deployer 行。

---

*本文件由调查子代理生成，未改动任何 Kotlin 与 `extract_spin_model.py`。*
