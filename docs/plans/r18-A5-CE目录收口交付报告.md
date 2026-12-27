# A5 — CE 目录收口与新载体配置（第 18 轮 P3）

范围：`craftengine/create/configuration/**` + 受控生成源说明 + 资源契约测试。
**未运行** Gradle／构建／测试／资源生成／服务器／部署／重载；未删除任何文件；未做 git 变更。

---

## 1. 规模与条目数变化（实测）

| 项 | 基线 | 现状 | 变化 |
|---|---|---|---|
| 配置文件数 | 34 | **37** | +3（`blocks/carriers.yml`、`furniture/legacy_sail_compat.yml`、`furniture/legacy_carrier_compat.yml`） |
| 配置总行数 | 29667 | **32022** | +2355 |
| items | 662 | **664** | +2（`vertical_gearbox`、`belt_cell`） |
| blocks | 161 | **232** | +71（`belt_cell` 1 + 帆类 17 + 座椅类 48 + 机械件 5） |
| furniture | 274 | **274** | 0（17+48 条从 `generated.yml` 迁到兼容层，总数不变） |
| recipes | 197 | **200** | +3（竖十字直接配方 + 双向 1:1 转换 ×2） |
| categories | 12 | **22** | 结构重构（单根、全可达） |

> furniture 总数不变是**刻意的**：A4 实测证明旧实体必须能解析，删掉定义会让迁移不可执行（见第 6 节）。

## 2. 新分类结构（`categories.yml` + `categories_generated.yml`）

单根 `create:root`（可见），其下三层：

```
create:root
├── create:connected            ▲ 已接入
│   ├── create:connected_kinetic        传动（22）
│   ├── create:connected_logistics      物流（6）
│   ├── create:connected_processing     加工（7）
│   └── create:connected_sails          风帆（17：帆框 + 16 色）
├── create:not_connected        ○ 未接入
│   ├── create:not_connected_kinetic    传动（20）
│   ├── create:not_connected_logistics  物流（33）
│   ├── create:not_connected_processing 加工（15）
│   └── create:not_connected_building   建材·家具（→ 下列 5 组）
│       ├── create:not_connected_building_material   机壳与构件（29）
│       ├── create:not_connected_furniture            家具陈设（→ 下列 5 组）
│       │   ├── create:clocks / seats / table_cloths / toolboxes / postboxes
│       ├── create:generated_decoration        装饰件（64）
│       ├── create:generated_material_blocks   建材方块（106）
│       └── create:generated_materials         材料（37）
└── create:equipment            装备（goggles）
```

**已接入的判定证据**（写在 `categories.yml` 顶部，可复核）：
- 传动 → `gear/GearType.kt` 枚举 + `ALIASES` + `GEARBOX_ITEM_IDS`；`GearKinematics.ratio` 覆盖
- 物流 → `LogisticsListener`（`BELT_CONNECTOR`/`BELT_FURNITURE`/`MECHANICAL_ARM`/`depot`/`chute` 分支）
- 加工 → `ProcessingDriver.HANDLED` = {CRUSHING_WHEEL, MILLSTONE, MECHANICAL_PRESS, MECHANICAL_MIXER}
  + `BasinMachines.BASIN_ID/BURNER_ID` + `WorldDeployerBehavior`（deployer）
- 风帆 → `WindmillStructure.isSail()` 认 `sail_frame` / `<color>_sail` 并统计帆数驱动轴承转速

**明确不当作已接入的证据**：`DecorativeBehavior`/`SeatBehavior`/`StorageBehavior` 三个类自身 KDoc 写明
「未实现/占位」；`sequenced_gearshift`、`rotation_speed_controller`、`speedometer`、`stressometer`、
各类 pulley、piston、bearing、turntable、crafter、ejector、roller、pump、drill、saw、fan 的 KDoc 均标注
「本批不做」→ 一律归「未接入」。

> 修掉的结构缺陷：`categories_logistics.yml` 原来定义了**第二个可见根** `create:logistics_belt`，
> 导致 `belt_connector` 同时出现在两个分类。已移除该分类定义（**只移除条目、文件保留并写明历史**）。

## 3. 新增载体方块（`blocks/carriers.yml`，1221 行）

### 3.1 `create:belt_cell`（传送带整格碰撞载体）
- 视觉：`transparent: true`（模型置空）；碰撞：整格 1×1×1。
- 状态机制：复用包内既有状态桶 `auto_state: {type: non_tintable_leaves, id: transparent}`
  —— **核对结果：该桶当前已被 47 个自定义方块共用**，加入不新增任何原版状态占用，
  未去抢玩家可触及的完整方块状态（不是随手选 stone/barrier）。
- settings：`is_suffocating/is_view_blocking/can_occlude/is_redstone_conductor` 全 `false`，
  `push_reaction: IMMOVEABLE`。
- 物品：`create:belt_cell`（内部件，无配方、不进分类）。

### 3.2 16 色帆 + `sail_frame`（六态透明载体）
每件 6 个 `appearance`，`normal`（`type: direction`，default `up`，values up/down/north/south/west/east）
→ 固定原版状态，全部 `transparent: true`：

| 态 | 绑定原版状态 | 真实 AABB |
|---|---|---|
| up | `iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]` | y 0–3/16 |
| down | `iron_trapdoor[facing=north,half=top,open=false,powered=true,waterlogged=false]` | y 13/16–1 |
| north | `iron_trapdoor[facing=north,half=bottom,open=true,powered=false,waterlogged=false]` | z 13/16–1 |
| south | `iron_trapdoor[facing=south,half=bottom,open=true,powered=false,waterlogged=false]` | z 0–3/16 |
| west | `iron_trapdoor[facing=west,half=bottom,open=true,powered=false,waterlogged=false]` | x 13/16–1 |
| east | `iron_trapdoor[facing=east,half=bottom,open=true,powered=false,waterlogged=false]` | x 0–3/16 |

`normal` 用非 `facing` 名称 → CE 不会在放置时自动改朝向，朝向由 A4 风帆域显式写入。
`powered`/`waterlogged` 不影响 AABB（原版 `TrapDoorBlock` 的 BOTTOM/TOP/*_OPEN_AABB 只由 open+facing+half 决定）。

## 4. 新增物品 / 配方

`create:vertical_gearbox`（`items/components.yml`）
- `block_item` → `block: create:gearbox`。**核对结论**：`create:gearbox` 是 `blocks/components.yml` 里
  活跃的真实方块（不是家具），因此 `block_item` 合法；竖型只是同一方块 `AXIS=X/Z` 形态。
- 图标 `create:item/vertical_gearbox`（上游 jar 真实存在，parent = `block/gearbox/item_vertical`）。

配方（`recipes/crafting.yml`，三条全部逐字对齐 `create-1.21.1-6.0.10.jar` 的 `data/create/recipe/crafting/kinetics/*.json`）：

| 配方 id | 类型 | 形状/原料 | 产出 |
|---|---|---|---|
| `create:vertical_gearbox` | shaped | `C C` / ` B ` / `C C`（C=cogwheel, B=andesite_casing） | vertical_gearbox ×1 |
| `create:vertical_gearbox_from_conversion` | shapeless | gearbox ×1 | vertical_gearbox ×1 |
| `create:gearbox_from_conversion` | shapeless | vertical_gearbox ×1 | gearbox ×1 |

`lang.yml` 新增 `item.create.vertical_gearbox: 竖直十字齿轮箱`（上游与普通齿轮箱同名，为可区分加前缀，已在文件内记录为第 2 处偏离）。

## 5. 逐 ID 保留 / 删除清单（**本轮删除 0 项**）

判定分布（664 件）：保留 409 / 保留并隐藏 243 / 候选移除 12。

**未删除任何条目**，理由：父代理要求「删项先交逐 ID 表与可执行迁移，不允许已删家具定义但旧世界身份无法加载/迁移；保守保留疑似家具，不以减少数量完成任务」。

剩余 12 个「候选」逐条复核后**全部判定保留**：

| id | 保留理由 |
|---|---|
| `andesite_belt_funnel` / `brass_belt_funnel` | 传送带漏斗，机械功能部件 |
| `creative_crate` / `creative_fluid_tank` | 创造模式物品 |
| `elevator_contact` | 电梯触点（红石件） |
| `encased_fluid_pipe` | 包壳流体管，流体系统部件 |
| `mechanical_piston_head` | 动力活塞内部部件（已被 GearType 消费） |
| `netherite_backtank` | 装备 |
| `powered_shaft` | 动力传动杆部件 |
| `pulley_magnet` / `rope` | 滑轮与绳索部件 |
| `steam_whistle_extension` | 蒸汽哨延长件 |

结论：**没有既能删、又不需要迁移旧世界存量的条目** —— 原报告的 164 项删除集不成立（把椅子/桌面/工具箱/邮箱也算成非家具）。

## 6. 旧 ID 迁移表与两阶段迁移机制

### 6.1 A4 实测结论（驱动本轮修复）

A4 取证：**旧世界里已放置的帆是 CE 家具实体。若 `furniture` 段先删掉这些定义，CE 启动时无法解析该 id
→ 旧实体既加载不出来也拆不掉 → 迁移无从执行。** 上一版 A5 交付删除了这 17 条定义，该做法**不可执行**，已修复。

### 6.2 阶段 1（当前状态）：保留可识别定义，不按坐标重建

新增 `craftengine/create/configuration/furniture/legacy_sail_compat.yml`（1186 行，17 条，
逐字取自 `.narrafork/backups/r18-20261107-164419/files/.../furniture/generated.yml`，未改写内容）。
它同时满足两个看似矛盾的要求：

| 要求 | 实现方式 |
|---|---|
| 旧存量必须**可识别、可加载** | furniture 段保留 17 条定义（16 色帆 + sail_frame） |
| 不能变成"永久可再生的旧形态" | 这些 id **无配方、不进任何分类**；物品侧已全部改为 `block_item`，新放置只会生成方块 |
| 拆除必须**无损** | 兼容层 `loot.arguments.item` 与 `settings.item` 仍指向 `create:<color>_sail`，而该 id 现在是**方块物品** → **拆旧帆 = 掉落新帆方块物品** |
| 不按坐标重建未知物 | A5 不做任何世界扫描/按位置生成；只提供定义与契约 |
| 不产生重复 ID 的 `.new.yml` | 唯一的家具定义来源是这个正式配置文件，`generated.yml` 里对应的 17 条已迁出（不双份） |

与既有设计一致：本包对 **46 个传动件**本来就同时保留 `furniture` + `blocks` 两份定义，
同样是为了旧锚点能加载（见 `furniture/components.yml` 的 DEPRECATED 说明）。帆沿用同一模式，不是新例外。

### 6.3 阶段 2：撤销条件与接线合同（归 A12）

- **撤销动作**：删除 `furniture/legacy_sail_compat.yml` 这**一个文件**（不是散落改多处）。
- **撤销判据**：`create:<16色>_sail` 与 `create:sail_frame` 的**旧家具实体计数 == 0**。
- **职责边界（A5 不越界）**：
  - A5 提供：配置形态（本兼容层）、契约测试、撤销说明；
  - **A12（r18-impl-resource）负责**：存量计数、release 门禁、以及判定"可以撤销"后执行删除文件。
- A5 本轮**未删除任何文件**，也**未**声称"已删除"。

### 6.4 逐 ID 迁移表

| ID | 旧形态 | 新形态 | 阶段 1 行为 | 阶段 2 |
|---|---|---|---|---|
| `create:<16色>_sail` | CE 家具（item_display 根 + interaction 点框，无真实碰撞） | CE 方块（六态 `normal`、透明、真实薄板 AABB） | 旧实体可加载；拆除掉新帆物品；不可再合成 | 存量归零后删除兼容层 |
| `create:sail_frame` | CE 家具 | CE 方块（同一套六态载体；id/物品/配方独立） | 同上 | 同上 |
| `create:belt_cell` | — | 新增方块（+内部物品） | 无旧存量 | — |
| `create:vertical_gearbox` | — | 新增物品（复用 `create:gearbox` 方块） | 无旧存量 | — |

**删除项迁移：无**（本轮未删任何 id，因此不存在"已删但旧世界无法加载"的情况）。

## 7. 被隐藏的内部物品（保留、不进分类）

243 件，规则写在 `categories_generated.yml` 头部：
`*_spin_layer`（含 `_x2/_x4/_x8`）、`*_motion_layer`、`*_static_layer`、`*_layer`、`*_plate`、
`*_casing`（真实机壳 `andesite_casing` 等 6 个除外）、`belt_segment_*`、`belt_cell`、
`blaze_display_*`、`blaze_cage_display`、`blaze_campfire_display`。

## 8. 测试改动（只写，未运行）

`plugin/src/test/kotlin/.../config/CEConfigIntegrationTest.kt`：
1. **删除** `assertTrue(checkedCount > 200, ...)` 阈值断言。它把「家具数量」当正确性，本轮家具构成变化后
   只能靠把 200 改成 100 求假绿。改为保留几何不变量（ground `translation.y` 不穿地）+ 断言非空。
2. **新增** `testCatalogReferencesResolve`：所有 `furniture:`/`block:` 指引必须能解析到真实定义。
3. **新增** `testBusinessSets`：4 类 × 16 色家具在册；关键机械件在册；帆/帆框**必须同时**有
   `blocks`（新放置目标）与 `furniture`（旧实体兼容层）；`belt_cell` 只能是方块、不得有家具定义；
   `vertical_gearbox` 不得单独注册为方块。
4. **新增** `testCarrierBlocks`：belt_cell 四个开关全关；白帆六态逐条绑定核对；102 条状态绑定 / 103 行透明。
5. `testYamlSyntax` 加入 `blocks/carriers.yml`、`furniture/legacy_sail_compat.yml`、`items/decoration.yml`、
   `items/logistics.yml`、`categories.yml`、`categories_generated.yml`、`recipes/crafting.yml`。

迁移契约断言（同 `testCatalogReferencesResolve` 内）：
- `furniture/legacy_sail_compat.yml` **必须存在**，且 17 个 id 的 `item:` 指向 create 物品（保证拆旧掉新）；
- 兼容层文本必须写明撤销条件（出现「阶段 2」或「撤销」）；
- 物品侧**不得**再出现 `furniture: create:<color>_sail`，且必须出现 `block: create:<color>_sail`
  （否则新放置仍走家具路径，兼容层就永久赖着不走）。

**刻意不做的断言**：不做「全库 `furniture ∩ blocks` 必须为空」——本包对 46 个传动件有意保留
`furniture` 定义以兼容旧世界锚点（见 `furniture/components.yml` 的 DEPRECATED 说明），
帆沿用同一模式；全局断言只会误红。

静态复核：用 `.tmp_r18/simulate_test.py` 按同样的行式解析规则复算，**全部断言在真实配置上成立**。

`tools/check_ce_config.py`：已核对其为 `rglob("*.yml")` 全目录遍历、无硬编码文件清单，
新文件自动纳入，无需改动路径扫描器。

## 9. 与 A2 / A4 / A6 规格的差异（重要，需集成确认）

1. **帆的迁移从「删定义」改为「两阶段保留定义」**（依 A4 实测结论）。上一版 A5 把 17 条家具定义直接删掉，
   A4 取证证明那样 CE 解析不了旧实体、迁移不可执行。现已恢复为独立的可撤销兼容层
   `furniture/legacy_sail_compat.yml`，撤销动作 = 删除该文件（判据与门禁归 A12）。
2. **`sail_frame` 已按补充契约改为六态载体方块**（不再是纯家具），与 16 色帆同一套状态表；
   身份 / 物品 / 配方保持独立，同时按第 1 条保留旧家具定义用于迁移。
3. **`push_reaction` 用 `IMMOVEABLE` 而非任务书写明的 `BLOCK`**：CE 现行正式名是 `IMMOVEABLE`，
   `BLOCK` 是其旧别名（CE `block/settings` 对照表），语义完全等价；用正式名避免后续被误改。
4. **A3 风车识别路径需迁移（阻塞项）**：`WindmillListener.sailBlockChanged()` 走原版 `BlockPlaceEvent`
   并判断 `block.type.key.key`，抓不到 CE 自定义方块；注释也仍写着帆是「CE 家具」。
   帆变成真实方块后，必须由 A3/A4 改用 CE 的 `CustomBlockPlaceEvent`/`CustomBlockBreakEvent` 驱动。
   **A5 不改 `windmill/**`（不在授权内）**。
5. **A6 半轴/轴形态**：A5 只提供 `vertical_gearbox` 物品与配方；`AXIS=X/Z` 的放置改写由
   `GearType.verticalGearboxPlacement` 提供、模型 `create:block/gearbox/item_vertical` 已存在。
   内部 motion/casing 物品（`gearbox_motion_layer`、`gearbox_casing` 等）**全部保留未动**。
6. **A2 传送带**：`create:belt_cell` 已就绪，`block_item` 自身落点可用；中段 carrier↔shaft 事务、
   交互路由仍待 A2/A12 接线。A5 未改任何 `machine/**` 代码。
7. **帆方块未挂任何 CE block behavior**（不加 `trapdoor_block`）：右键/红石都不会改外观状态，
   这是「运行期不能改形」的实现方式。若 A4 的放置链路需要别的写入口，请明确告知，A5 不擅自加 behavior。

## 9.1 本报告自身的更正记录

| 上一版说法 | 现状 | 依据 |
|---|---|---|
| 「16 色帆/帆框家具定义应删除」 | **撤销**，改为两阶段保留 | A4 实测：删掉后 CE 无法解析旧实体 |
| 「`open=true` 四种铁活板门状态在普通建筑里并不罕见」 | **撤销**（错误） | `BlockSetType.IRON` 手开/风弹均为 false，且放置与红石路径恒 `OPEN == POWERED` → 这 6 个不一致组合不可达 |
| 「`furniture` 274 → 257」 | 更正为 **274 → 274**（17 条迁到兼容层） | 磁盘实测 |

## 10. 未验证项 / 实机核对步骤（由用户执行）

1. **帆的原版状态占用（已用源码核实，结论与我上一版报告相反）**

   **上一版报告的错误结论已撤销**：我曾写「`open=true` 的四种状态在普通建筑里并不罕见」——这是凭直觉判断，**错**。

   源码依据（`.tmp_r18/mcsrc` = `server-26.3.jar` + CFR 反编译，非推测）：

   | 证据点 | 源码事实 |
   |---|---|
   | `BlockSetType.IRON` | `(canOpenByHand=false, canOpenWithWindCharge=false)` |
   | `TrapDoorBlock.useWithoutItem` | `if (!type.canOpenByHand()) return PASS;` → 铁活板门**不能手开** |
   | `TrapDoorBlock.onExplosionHit` | 要求 `canOpenWithWindCharge()` → 铁活板门**风弹也不能开** |
   | `TrapDoorBlock.neighborChanged` | `signal = hasNeighborSignal`，先 `setValue(OPEN, signal)` 再 `setValue(POWERED, signal)` → 红石路径**恒 `OPEN == POWERED`** |
   | `TrapDoorBlock.getStateForPlacement` | 仅 `hasNeighborSignal` 时置 `(OPEN=true, POWERED=true)`，否则保持默认 `(false,false)` → 放置路径**恒 `OPEN == POWERED`** |
   | `TrapDoorBlock.toggle` | 只有木系（`canOpenByHand=true`）经 `state.cycle(OPEN)` 才会产生 `open=true/powered=false` |

   → 本文件绑定的 6 个状态**全部是 `open ≠ powered` 的不一致组合**，因此
   **不在普通玩法（放置 / 手开 / 风弹 / 红石）的可达状态集合内**：
   普通建筑里玩家放的铁活板门是 `(open=false,powered=false)`，被红石打开的是 `(open=true,powered=true)`，
   两者都与这 6 个状态不冲突。

   **残余风险（不承诺客户端侧兼容，仅如实列出）**：这些状态仍可由 `/setblock`、结构方块 / NBT 结构、
   世界生成或其它插件直接写 `BlockData` 造出来。那类**已存在的**方块会被本包接管外观而看不见。
   因此实机核对要查的是「本服是否有人用管理员指令 / 结构 / 其它插件造过这几个状态」，
   而不是「普通建筑里常不常见」。

   若该残余风险不可接受，回退方案（AABB 完全相同，可择一）：
   - 把 `open` 系列改用 `(open=true,powered=true)` 的另一半状态；
   - 或把帆载体拆到第二种活板门材质上（碰撞形状与原版活板门完全相同）。

2. `/ce reload all` 后检查控制台：`resource.block.state.real_state_conflict` /
   `resource.block.state.model_conflict` / `visual_state_exhausted` 三项必须为空。
   16 色共用同一组 6 个状态是刻意的：CE 的 `model_conflict` 只在「同一状态绑了两个不同模型」时报，
   本组外观全部无模型；服务端真实状态由 CE 自己的状态池分配，与视觉状态不是同一件事。
3. `/ce` 物品浏览器逐层点开：已接入 4 组 / 未接入 4 组是否正常展开、16 色帆与帆框是否在「风帆」组。
4. 放置/破坏 `create:<color>_sail`（6 个 `normal` 朝向各一次）：碰撞是否为对应薄板、是否无视觉几何、
   右键与红石是否**不能**改变形态（本方块未挂任何 CE block behavior，这是「不改形」的实现方式）、活塞是否推不动。
5. `create:belt_cell`：站上去是否为整格顶面、是否不窒息/不挡视线。
6. `vertical_gearbox`：工作台直接配方、与 `gearbox` 双向转换、放置后轴是否落在 X/Z、掉落是否按轴给对应物品。
7. **旧世界存量（两阶段迁移，见第 6 节）**：拆一座旧帆家具，确认掉落的是**新帆方块物品**且不报错；
   确认这些 id 无法再被合成/放置成家具形态。
8. 未运行任何测试：1387 用例的历史通过记录**不能**代表本次改动。

## 11. 本轮增量：座椅/工具箱/邮箱 48 载体 + 桌布零碰撞（第二批）

### 11.1 新增 48 个透明整格载体方块（`blocks/carriers.yml`，现共 66 个）

`create:<16色>_seat|_toolbox|_postbox`，全部：
`auto_state: {type: non_tintable_leaves, id: transparent}` + `transparent: true`，
四个副作用开关全 `false`，`push_reaction: IMMOVEABLE`，`loot: default:loot_table/self`。

- **整格 1×1×1**：用户已明确允许座椅碰撞 `0.98 → 1.0`，座椅/工具箱/邮箱统一成完整立方体，
  避免同一批家具出现三种碰撞高度。
- **不挂任何 CE block behavior**（不加 `seat_block` / `storage_block`）：这两个行为在本插件里都是
  「占位未实现」（`SeatBehavior` / `StorageBehavior` 的 KDoc 自述）。挂上去只会制造「看起来能坐/能存」的假象，
  也违反「不以空 Behavior 当完成」。真正的坐姿/存取由插件托管层实现。

### 11.2 物品侧

`items/logistics_items.yml` 中 48 件由 `furniture_item` 改为 `block_item`：
```yaml
    behavior:
      type: block_item
      block: create:<color>_seat|_toolbox|_postbox
```
**先有方块、再改物品**——不是"把物品指向一个还不存在的 block"。

### 11.3 旧家具两阶段兼容（新增 `furniture/legacy_carrier_compat.yml`，48 条）

与帆同一套机制：48 条从 `furniture/generated.yml` **逐字迁出**（`generated.yml` 10744 → 7927 行，现 200 条家具）。
- 旧实体可解析、可拆；`loot` / `settings.item` 指向 `create:<color>_seat|_toolbox|_postbox`（现为方块物品）→ **拆旧掉新**；
- 座椅旧存量 `shulker` scale 按用户许可 **0.98 → 1.0**（16 处）；
- 无配方、不进分类 → 玩家无法再造出家具形态；
- 撤销 = 删除该文件；判据与门禁归 A12，且**不能只扫已加载区块就撤销**。
- **不重复 ID**：同一 id 在 `furniture` 段只有一处定义（从 generated 迁到 compat，不是两边都有）。

### 11.4 桌布：零碰撞，且刻意不配方块

桌布**不进 `blocks`**，保持 `furniture` 定义，碰撞箱为 `type: interaction`（无 AABB 硬碰撞，只有点击框）。
契约测试逐条断言：桌布不得出现在 `blocks`、不得出现 `type: shulker`、必须出现 `type: interaction`。
视觉与「持久位置射线托管」由 `preserve/**` + A12 负责，**CE 侧不提供任何硬碰撞**。

### 11.5 ⚠ 待仲裁的口径冲突（已发 A12）

A12 的假设是「座椅整格碰撞是 preserve 运行期策略，CE 侧不需要提供碰撞」；
但父合同要求「座椅类 = 透明整格 carrier 方块」，两者对**新放置**而言相反：
方块形态的碰撞来自原版方块状态本身，CE 侧**确实提供**整格碰撞。

已向 A12 提出并建议：新放置由 CE 方块独占碰撞、preserve 只做视觉，**不要**为这 48 个 id 再生成 Box
（否则双重阻挡）。**等 A12 确认后**若要求方块零碰撞，需改载体状态并另行确认服务端碰撞来源。

### 11.6 桌布收口：已完成（A12 接线后就位）

A12 已实接「67 项唯一放置 fail-closed、成功扣物品、桌布 rayClick / LEFT_CLICK 拆除、区块恢复」，
preserve 已交付 `PreserveCarrier.placeFromPreview`，因此**三条前置条件已满足**，A5 完成收口：

**改动**：`items/logistics_items.yml` 里 19 件桌布**去掉 `behavior:` 段**（1219 → 1124 行），
成为**普通自定义物品**：
- 保留 `material` / `data.item_name` / `data.lore` / `model`（外观、堆叠、图标全不变）；
- 保留 19 条合成配方（实测 `result: { id: <cloth> }` 命中 19 条）；
- **不造 block 引用**（`block_item` 命中 0）：桌布零碰撞，CE 无法表达"有方块但零 AABB"。

**为什么这样就能让右键只由插件托管**（读实接代码得出，非推测）：
- `listener/BlockBehaviorListener.kt` 的 `routeOf()` 对 preserve 家族返回 `InteractRoute.PlaceByPreview`，
  由 `PreserveCarrier` 独占放置，**成功返回 `Placed` 才扣物品**，Occupied/NotRegistered/VisualUnavailable/Refused 一律不掉物品（fail-closed）；
- `preserve/PreserveCatalog.kt` 的 `familyOf()` **按 id 后缀**判定家族（`*_table_cloth` → `TABLE_CLOTH`），
  **不依赖 item 的 behavior** → 去掉 `furniture_item` 后 preserve 仍认得出桌布，且该家族 `zeroCollision = true`。
- 去掉 `furniture_item` 后，CE 不再有"右键放置家具"的入口 → **新放置不再产生 CE 家具根**。

**旧存量不动**：19 条桌布家具定义仍留在 `furniture/generated.yml`，供可信迁移兼容与旧实体解析；
撤销口径同样归 A12 门禁，A5 不删任何存量身份。

**契约测试**：新增 `testTableClothIsPluginHostedOnly`（只写不跑），逐条断言桌布物品
无 `furniture_item`、无 `furniture:` 绑定、无 `block_item`/`block:` 引用、保留 `material` 与原模型图标；
旧家具定义必须存在；不得出现在 `blocks/carriers.yml`；配方至少保留若干条。
已用静态脚本复算：**全部成立**（桌布 19 条：plain-item / interaction-only / 无方块）。

### 11.6.1 关于 `furniture/belt.yml` 的口径（preserve 提出，A5 记录）

preserve 把 `legacy_carrier_compat.yml` 当作「桌布之外的唯一旧定义来源」；
`furniture/belt.yml`（1 条 `create:belt` 真实根）**不在** preserve 的四类家族里，preserve 不读它。
将来若它要迁移，**必须另立入口**，不得塞进 preserve 的四类家族中。A5 未改该文件。

### 11.7 CE 方块/家具同名不冲突（已用字节码确认）

`javap` 实测 `.tmp_r18/ce-2610`：

```
CraftEngineBlocks.byId(Key)    → BlockDefinition       // loadedBlocks():    Map<Key, BlockDefinition>
CraftEngineFurniture.byId(Key) → FurnitureDefinition   // loadedFurniture(): Map<Key, FurnitureDefinition>
```

两套**独立注册表、独立 Map、独立 byId**，同名 id 各查各的，互不覆盖 → 旧家具定义仍可解析、迁移可行。
旁证：本包在我改动前已有 **46 个传动件**同时具备 furniture 与 blocks 定义并在服上运行，非本轮新引入的例外。

另：**CE 无法表达「有方块但零 AABB」**——方块碰撞形状继承被绑定的原版状态，配置层没有自定义碰撞形状字段
（`non_tintable_leaves` 是完整立方体，`sugar_cane`/`kelp` 只是细小形状而非零碰撞）。
因此桌布若要零碰撞，就**必须没有方块**；「零 AABB 方块」这条路在 CE 里不存在。

## 12. 剩余家具逐 ID 归域（274 条，已产出 JSON）

**机读产物**：[r18-A5-剩余家具逐ID归域.json](r18-A5-剩余家具逐ID归域.json)
（每条含 `id` / `domain` / `has_native_block` / `item_behavior` / `placement_path` / `collision` /
`element_types` / `hitbox_types`，供下一批有限实施按 id 排期，不是只给类别计数）

实测汇总（274 = `generated.yml` 200 + 帆兼容 17 + 座椅兼容 48 + `belt.yml` 1 + 其它 8）：

| domain | 条数 |
|---|---|
| A 已接入·新放已换方块、存量待迁 | 32 |
| B 未接入·机械件（保留） | 79 |
| C 未接入·装饰建材（保留） | 62 |
| D 桌布（零碰撞 · 插件托管） | 19 |
| E 其它装饰/杂项（保留） | 82 |

| 维度 | 分布 |
|---|---|
| 已有原生 CE 方块 | 111 |
| 放置路径 `ce-block` | 111 |
| 放置路径 `ce-furniture` | 143 |
| 放置路径 `plain-item`（桌布，已去 behavior） | 19 |
| 放置路径 `no-item`（`create:belt`，由连接器生成） | 1 |
| 碰撞 `shulker-hard` | 179 |
| 碰撞 `interaction-only`（无硬碰撞） | 95 |
| 定义无 `elements`（**仍有根**，见 12.1） | 10 |

**下一批实施纪律**：按 JSON 里的 `domain` + `collision` 逐条决定，
**不搞"把所有形状统一变整格"** —— 只有确实需要整格阻挡的才设 `collision: full`；
零碰撞类（桌布 19 条）永远不配方块。


本轮 48 + 17 是初批，**不是全部 P4**。剩余家具按域归属如下（`furniture/generated.yml` 200 条）：

| 域 | 条数 | 处置 | 代表 id |
|---|---|---|---|
| A 已接入·新放已替换为方块、存量待迁 | 25 | 保留家具定义供旧存量加载；新放置走 blocks | `cogwheel` `shaft` `gearbox` `millstone` `mechanical_press` `basin` `blaze_burner` `mechanical_arm` `depot` `chute` `belt` … |
| B 未接入·机械件（保留） | 79 | 保留；功能未做，归「未接入·传动/物流/加工」 | `andesite_funnel` `item_vault` `packager` `encased_fan` `mechanical_drill` `rope_pulley` `stock_ticker` `steam_engine` … |
| C 未接入·装饰建材（保留） | 63 | 保留；完整建材或装饰，归「未接入·建材家具」 | `*_window` `*_bars` `*_door` `*_pillar` `*_ladder` `*_scaffolding` `*_nixie_tube` … |
| D 桌布（零碰撞·插件托管） | 19 | **不配方块**，interaction 零碰撞 | `andesite/brass/copper/16色` `_table_cloth` |
| E 其它装饰/杂项（保留） | 14 | 保留，归「未接入」 | `chocolate` `honey` `desk_bell` `*_bell` `rose_quartz_block` `turntable` `smart_chute` … |

其中 **A 类是「原机械件新放已替换 / 存量待迁」**：它们已经有方块身份，家具定义仅为旧锚点兼容，
与帆/座椅同一套两阶段模型，撤销条件同 A12 门禁。

### 12.1 真实家具根（P4 清理口径）

**更正上一版报告的结论**：我曾写「6 条无 `elements` 的家具 → 无展示根」，这是**错的**，
把「定义里没有元素」误当成「不产生实体」。

正确口径：**CE 家具的构造强制产生根实体**。只要这个 id 仍被注册为 `furniture`，
CE 在放置/加载时就会建家具根（ItemDisplay 根 + interaction 实体），
**与定义里写不写 `elements` 无关**。因此：

- 按变体 `elements` 实测：194 条含 `item_display`、6 条只有 `hitboxes`
  （`crushing_wheel`、`flywheel`、`gantry_shaft`、`large_water_wheel`、`turntable`、`water_wheel`）；
- 但这 **6 条同样有家具根**，只是模型/旋转不靠元素表达。**定义 ≠ 实体数量**，
  不能据此把它们算成「已无根」或「无需清理」。

**结论**：`furniture` 段现有的 **274 条全部是真实根来源**，P4 清理必须按实体实例数逐格核销，
不能按定义数或「有无 elements」估算。

其中包含 A 类 25 个「新放置已替换为方块」的 id —— 新放置不再走家具，但**旧存量仍是真实根**，
清理时不能因为"已换成方块"就跳过。另：`legacy_sail_compat.yml`(17) +
`legacy_carrier_compat.yml`(48) + `furniture/belt.yml`(1) 也是真实根，
共 66 条存量，存在期由 A12 门禁决定。

### 12.2 与 A12 的碰撞归属裁决（已确认）

- **新放置**：CE 方块独占整格碰撞；preserve **只做纯包视觉**，不为这 48 个 id 生成 `Box`（否则双重阻挡）。
- **旧存量**：CE 家具 `shulker` 提供碰撞（座椅已按用户许可 0.98→1.0）；preserve 同样不重复加 `Box`。
- **桌布**：CE 侧无方块、无 `shulker`，仅 `interaction` 点击框 → 零碰撞；位置由 preserve 用持久位置判定。
- 一句话：**碰撞永远只有一层来源**；插件 `Box` 只用于没有 CE 载体的纯包家具。
- A12 已同意把 `legacy_carrier_compat.yml` 纳入同一两阶段门禁且**分开记账**（`carrier-claims.yml`），
  保持「非空 + 全部完成 + `complete: true`」，未加载区块永不计入；该清单待 preserve 落地后实现。

**明确不做**：不通过给这些家具补空 `DecorativeBehavior`/`SeatBehavior` 认领来"完成"它们的接入；
空行为不构成已实现，分类里一律归「未接入」。

## 13. 第二批 17 项零碰撞装饰（**已完成落地**）

### 13.1 前置条件全部满足（逐条自读代码核实，不据转述）

| 条件 | 状态 | 我的核实证据 |
|---|---|---|
| preserve 落盘 WINDOW/BARS 家族 | ✅ | `PreserveCatalog.kt` 的 `enum class Family` 已有 `WINDOW("window")`、`BARS("bars")` |
| `familyOf` 认得出且排除 copycat_bars | ✅ | 走 `EXPLICIT_ZERO_COLLISION` **显式白名单 17 项**；`EXCLUDED_IDS` 含 `copycat_bars`；后缀匹配分支显式跳过 WINDOW/BARS |
| A12 分派覆盖普通物品 + fail-closed | ✅ | `BlockBehaviorListener` 中 `familyOf != null` → `PreserveCarrier.placeFromPreview`，`Placed` 才扣物品，其余一律 cancel |
| 无 behavior 的物品仍能取到 CE id | ✅ | 自读 `gear/CeItemId.kt`：读 `CraftEngineItems.getCustomItemId`（custom_data 的 `craftengine:id`）+ SNBT 回退，**与 behavior 无关** |

preserve 曾担心「无 behavior 的 CE 物品取不到 id 会变成右键无反应」——该风险**不存在**，已由源码排除。

### 13.2 实际改动

`items/decoration.yml`：17 件删除 `behavior:` 段（**855 → 769 行**），改为普通自定义物品：
- 保留 `material` / `data` / `model`（外观、图标、堆叠不变）；
- **不造 block 引用**、**不新增碰撞**（原家具命中框本就是 `interaction`，零 AABB）；
- `copycat_bars` **原样保留** `furniture_item`（实测 `*_bars` 共 4 个，后缀匹配会误伤，故用显式集合）。

**ID 集合（14 窗 + 3 栏杆，显式）**：`acacia/bamboo/birch/cherry/crimson/dark_oak/industrial_iron/jungle/mangrove/oak/ornate_iron/spruce/warped/weathered_iron_window` + `andesite/brass/copper_bars`。

### 13.3 旧家具定义：**原地保留，不迁移**

preserve 已确认并更正其原判断（「零碰撞所以不需要保留旧定义」是错的——**零碰撞 ≠ 没有根**，
CE 家具只要仍是 `furniture` 定义就会造根）。因此这 17 条定义继续留在 `furniture/generated.yml`：
- 新形态是"无方块无实体"，**没有可迁入的新身份载体**，建兼容层文件会是空壳；
- 撤销动作 = 删除这 17 个条目；判据：17 个 id 旧实体计数 == 0 **且** 管理员 `complete: true`；
- 未加载区块永不计入；A5 不自行删除。

### 13.4 合同测试（只写不跑）

新增 `testWindowAndBarsArePluginHostedOnly`：
- 断言集合恰为 **17 项**（不用后缀）；
- 逐条：无 `furniture_item`、无 `furniture:` 绑定、无 `block_item`、无 block 引用、保留 `material` 与原模型图标；
- `copycat_bars` 必须**仍是** `furniture_item`；
- 17 条旧家具定义必须在 `generated.yml`；
- 17 项不得出现在 `blocks/carriers.yml`。

静态复算：**全部成立**（17 项无 behavior、copycat 未动、旧定义在、无方块）。

### 13.5 事实更正（按具体 ID 与域表述，不用笼统"5 台=全部"）

机读修正表：[r18-A5-事实核对修正表.json](r18-A5-事实核对修正表.json)

**① `block_item` 口径混用**

| 说法 | 实测 |
|---|---|
| 「111 block_item = 48 载体 + 17 帆 + 46 传动」 | `block_item` 物品实际 **227**（48 + 17 + **162**）；111 是「furniture 定义中同时存在同名原生方块」的条数（`has_native_block`），不是物品种数 |

**② 「仍 `furniture_item` 且无原生方块」的准确口径（我上一版只报 5 台，不完整，已更正）**

- **全量**：`furniture_item` 且无原生方块 = **126 件**。
- 其中**有业务链**的是 **13 件**，按 ID 列出（不可互相替代、不可笼统合并）：

| # | ID | 来源 |
|---|---|---|
| 1 | `create:basin` | A5 实查（域 A 有业务子集） |
| 2 | `create:blaze_burner` | 同上 |
| 3 | `create:chute` | 同上 |
| 4 | `create:depot` | 同上 |
| 5 | `create:mechanical_arm` | 同上 |
| 6 | `create:andesite_funnel` | mechanical-root 补列，A5 已实查确认 |
| 7 | `create:brass_funnel` | 同上 |
| 8 | `create:fluid_tank` | 同上 |
| 9 | `create:creative_fluid_tank` | 同上 |
| 10 | `create:rope` | 同上 |
| 11 | `create:chocolate` | 同上 |
| 12 | `create:creative_crate` | 同上 |
| 13 | `create:honey` | 同上 |

- 与「已 `block_item` 且有原生方块的 12 台」**不重叠**：`millstone`、`mechanical_press`、`mechanical_mixer`、
  `crushing_wheel`、`deployer`、`speedometer`、`stressometer`、`rotation_speed_controller`、
  `sequenced_gearshift`、`mechanical_crafter`、`weighted_ejector`、`mechanical_roller`。
- `create:belt` 无 item（由 `belt_connector` 生成），不计入任何计数。

**③ 域 A 更正**：旧 JSON「新放已换方块 25」→ 实际 **20** 台；那 5 台新放置**仍走 CE 家具根**。

**④ `blaze_burner` 文件位置核准（父代理提出）**：
`blocks/blaze_burner.yml` 的顶层键是 **`furniture`**（1 条），**不是** `blocks` 段。
→ **文件所在目录不能当资源类型判据**；该文件实际注册的是**家具**，所以 `create:blaze_burner`
仍是家具根来源，且没有原生方块。

**未按其说改任何配置**：上述 13 件的配置一律保持原样，仅更正事实表。**当前不解锁机械配置变更。**

## 14. 变更文件清单

| 文件 | 变更 |
|---|---|
| `blocks/carriers.yml` | **新增**（71 个透明载体：belt_cell 1 + 帆类 17×六态 + 座椅类 48 整格 + 机械件 5） |
| `furniture/legacy_sail_compat.yml` | **新增**（17 条帆/帆框旧家具定义 = 阶段 1 无损迁移兼容层，可整体撤销） |
| `furniture/legacy_carrier_compat.yml` | **新增**（48 条座椅/工具箱/邮箱旧家具定义；座椅 shulker scale 0.98→1.0） |
| `items/logistics_items.yml` | **48 件**座椅/工具箱/邮箱：`furniture_item` → `block_item`；**19 件桌布**去掉 `behavior:` 段变普通物品 |
| `items/decoration.yml` | **17 件**窗/栏杆去掉 `behavior:` 段变普通物品（855 → 769 行；`copycat_bars` 未动） |
| `items/decoration.yml` | 16 个帆：`furniture_item` → `block_item`；段注释改为迁移说明 |
| `items/kinetic.yml` | `sail_frame`：`furniture_item` → `block_item` |
| `items/components.yml` | 新增 `vertical_gearbox` |
| `items/logistics.yml` | 新增内部件 `belt_cell` + lang 键 |
| `furniture/generated.yml` | 移除 17 条（迁到兼容层），10744 → 9558 行 |
| `recipes/crafting.yml` | +3 条配方 |
| `lang.yml` | +1 键（vertical_gearbox） |
| `categories.yml` | 完全重构（单根、三层、证据锚点注释） |
| `categories_generated.yml` | 重划为 3 组（decoration 64 / material_blocks 106 / materials 37） |
| `categories_logistics.yml` | 移除第二个可见根分类，保留历史说明 |
| `tools/gen_ce_config.py` | 头部写入「已与人工配置脱节、禁止重跑」的 4 条差异说明（**未改其路由逻辑**） |
| `plugin/src/test/.../CEConfigIntegrationTest.kt` | 见第 8 节 |

取证/校验脚本（仅本地分析，未纳入交付）：`.tmp_r18/{inv_ce,rich_ce,kt_scan,table_ce,check_cats,simulate_test,decide_delete,regen_categories,remove_sail_furniture,make_legacy_sail_compat}.py`

## 15. 本批：五台机械件新载体（basin/blaze_burner/chute/depot/mechanical_arm）

### 15.1 实读前提（5/5 核准，非转述）

这 5 台原家具命中框实测均为 `shulker / position 0,0,0 / direction up / scale 1.0 / peek 0`
→ AABB `(0,0,0)→(1,1,1)` **整格**，所以整格透明方块是**等价替换**（不是放大、不是半格）。

### 15.2 新增 5 个载体方块（`blocks/carriers.yml`，现 71 个）

| id | 行号 | 硬度 | 音效 | 工具标签 |
|---|---|---|---|---|
| `create:basin` | 2094 | 2.5 | copper | pickaxe |
| `create:blaze_burner` | 2127 | 3.0 | metal | pickaxe |
| `create:chute` | 2160 | 2.0 | copper | pickaxe |
| `create:depot` | 2193 | 2.0 | wood | axe |
| `create:mechanical_arm` | 2226 | 2.0 | copper | pickaxe |

全部：`non_tintable_leaves` + `id: transparent` + `transparent: true`（**不新增状态桶**）；
`is_suffocating/is_view_blocking/can_occlude/is_redstone_conductor` 全 `false`；`push_reaction: IMMOVEABLE`；
`loot: default:loot_table/self`；**无 `properties:`**（朝向由插件持久化，防状态爆炸）；**无 `luminance`**（blaze 亮度包侧锁 15/15）。

### 15.3 物品绑定（只改绑定，material/data/model 一字未动）

`items/processing.yml:12`(basin)、`items/blaze_burner.yml:13`、`items/logistics_items.yml:227`(chute)/`:325`(depot)、`items/misc.yml:217`(arm)
→ `furniture_item` 改为 `block_item` + `block: create:<id>`。

### 15.4 旧家具定义：删除计数 = 0

`furniture/generated.yml:760`(basin)、`:1616`(chute)、`:2742`(depot)、`:4806`(mechanical_arm)
+ `blocks/blaze_burner.yml:19`(blaze_burner) —— **全部原地保留**。

⚠ `blocks/blaze_burner.yml` 顶层键是 **`furniture:`**（不是 `blocks:`）：**文件目录 ≠ 资源类型**，
已写进契约测试防回归。

### 15.5 契约测试（新增 `testMachineCarriers`，只写不跑）

14 条断言（详见交接）：状态桶/透明/四开关/活塞不可推/无 properties/掉落范式/item 自指/无 luminance/
`block_item` 绑定/无 furniture 残留/material·item_name·model 保留/旧定义仍在/blaze 文件顶层是 furniture。

### 15.6 一处过期断言已同步修正

`testCarrierBlocks` 里 `transparentCount` 原写死 151，本批 +5 后实为 **156**；已同步为 156
（`belt_cell 1 + 帆类 17×6 + 座椅类 48 + 机械件 5`）。实测 156 行、`iron_trapdoor` 绑定仍 102。

### 15.7 明确未解锁

`andesite_funnel`、`brass_funnel`、`fluid_tank`、`creative_fluid_tank`、`rope`、`chocolate`、
`creative_crate`、`honey` 这 8 件**仍是 furniture_item 且无原生方块**，本批**未解锁、未改动**。
