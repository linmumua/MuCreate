# r18 — 保留家具纯包托管（preserve/**）交付报告

范围：**仅** `plugin/src/main/kotlin/com/linmumua/mucreate/preserve/**` 与 `plugin/src/test/kotlin/com/linmumua/mucreate/preserve/**`。
**未改** `sail/**`、`virtual/**`、`listener/**`、`resource/**`、任何 `craftengine/**` 或 `items/**` 配置。
**未运行** Gradle / 构建 / 测试 / 资源生成 / `/ce reload` / 服务器 / 部署；**未做** git 变更；**未删除**任何文件。

用户本轮裁决（已按其执行）：*允许原 0.98 座椅改 1.0 整格（每侧 +0.01），桌布仍零碰撞，旧实体仍必须可信持久归属才迁移。*

---

## 1. 实际分类清单（实测，不是估计）

对 `craftengine/create/configuration/**` 逐项解析后的**真实**结果：

| 家族 | 数量 | 构成 | 新形态 | 碰撞来源 |
|---|---|---|---|---|
| 座椅 `*_seat` | 16 | 16 色 | CE 载体方块（A5 已落盘） | **方块本身**（整格 1×1×1） |
| 工具箱 `*_toolbox` | 16 | 16 色 | 同上 | 同上 |
| 邮箱 `*_postbox` | 16 | 16 色 | 同上 | 同上 |
| 桌布 `*_table_cloth` | **19** | 16 色 + `andesite`/`brass`/`copper` | **无方块、无实体** | **零**（持久位置 + 射线） |
| 窗 `*_window` | **14** | 木质 11 + 铁质 3（`industrial_iron`/`ornate_iron`/`weathered_iron`） | **无方块、无实体** | **零**（同上） |
| 栅栏 `*_bars` | **3** | `andesite`/`brass`/`copper` | **无方块、无实体** | **零**（同上） |
| **合计** | **84** | | | |

> 第二批（17 件）与第一批（67 件）合并后共 **84 件**。第二批**不含** `copycat_bars`：
> 实测 `*_bars` 后缀在配置里共 4 个，其中 `copycat_bars` 是复制外观工具件，本轮明确排除。

以下是**同一份实测**得出的、必须说清的三件事：

1. **材料色桌布是 3 件，不是 0 件**。`grep _table_cloth` 只按 16 色去数会漏掉这 3 件、把 67 说成 64。
2. **这 84 件不是"剩余家具"的全部**。同期 `generated.yml` 有 200 条家具、`legacy_carrier_compat.yml` 48 条、`furniture.yml` 2 条；本模块只认 84 件，其余**不迁移、也不声称已迁移**。测试 `目录里的其它家具不会被误认成保留家具` 断言 `familyOf(cuckoo_clock|basin|andesite_tunnel)==null` 且 `catalog.size > 84`。
3. **配置在 19:13 被 A5 变化过**：`generated.yml` 里 seat/toolbox/postbox 命中由 48 变为 **0**，48 条旧定义迁入新文件 `legacy_carrier_compat.yml`；桌布 19 条、窗 14 条、栅栏 3 条仍在 `generated.yml`。本模块的 `SOURCE_FILES` 就是按这个现状定的（先兼容层、后 generated），跨文件同 id 时**先出现者生效**并记 `lastConflicts`。

逐族逐字实测值（`PreserveCatalogTest` 全部断言）：

| 家族 | `translation` | 命中框 | `scale` | `blocks_building` | `can_use_item_on` |
|---|---|---|---|---|---|
| 座椅 | `0,0.5,0` | `shulker` | **1.0**（A5 已把 0.98 上调） | false | false |
| 工具箱 | `0,0.5,0.0312` | `shulker` | 1.0 | true | true |
| 邮箱 | `0.0312,0.5,0` | `shulker` | 1.0 | true | true |
| 桌布 | `0,1.125,0` | `interaction` w=1 h=1 | — | false | true |
| 窗（14） | `0,0.5,0` | `interaction` w=1 h=1 | — | false | true |
| 栅栏（3） | `0,0.5,-0.0312` | `interaction` w=1 h=1 | — | false | true |

### 第二批（17 件零碰撞装饰）的判定方式

`Family` 新增 `WINDOW` / `BARS`，两者 `zeroCollision = true`。**家族判定用显式白名单**
（`EXPLICIT_ZERO_COLLISION`，恰好 17 项）+ `EXCLUDED_IDS = {"copycat_bars"}`，
**不用后缀匹配** —— 反证：`*_bars` 现有 4 个，后缀匹配会把 `copycat_bars` 抢进来。
零碰撞 ⇒ `carrierBlockId() == null` ⇒ 放置时不放方块，只有 Host 持久记录 + 纯包视觉 + 射线点击。

---

## 2. 新增文件与职责

| 文件 | 行数 | 职责 |
|---|---|---|
| `preserve/PreserveCatalog.kt` | 400 | SnakeYAML 解析家具配置→变体/元素/命中框；家族判定；载体 id 推导；启用期绑定 `install/uninstall` |
| `preserve/PreserveGeometry.kt` | 191 | 纯函数：命中框→Box、碰撞口径、元素→Transformation、射线/slab 相交 |
| `preserve/PreserveDisplay.kt` | 377 | 纯包视觉：发布/摘除、区块卸载/加载复建、身份物品 `item_model` 补写 |
| `preserve/PreserveCarrier.kt` | 409 | 事务：`placeFromPreview`/`place`/`breakAt`/`clickAt`/`tableclothAt`/`rayClick`/`probeCarrierId` |
| `preserve/PreserveMigration.kt` | 320 | ClaimStore 驱动的旧家具迁移：预检→认领→放方块→删旧根→回读→发布，全链路回滚 |
| `test/.../PreserveCatalogTest.kt` | — | 对真实配置断言 67 项、逐族数值、载体方块契约 |
| `test/.../PreserveGeometryTest.kt` | — | 纯几何/射线/零碰撞口径 |

### 关键设计（每条都对应一个"不这么做就会错"的理由）

1. **碰撞只有一层来源**：48 件 `collision = emptyList()` —— A5 的透明载体方块本身提供原生整格 1×1×1；插件再登记 Box 就是两层。桌布同样 `emptyList()`（原本就没有 AABB，给整格方块是用户明确禁止的偷换）。
2. **桌布零实体**：世界不放方块、不 spawn 实体，靠 `PacketFurnitureHost` 持久记录（身份+格位）+ 射线盒相交点击。`rayClick` 只遍历**已登记记录**，不扫世界、不按 `create:*` 前缀认领。
3. **姿态逐字取自配置**：`translation`／`scale`／`rotation` 原样进换换，不写死"模型居中"。工具箱/邮箱的 `0.0312`、桌布的 `1.125` 一旦被抹平只会在实机上表现为"看着有点歪"。
4. **元素/命中框保留完整 `raw`**：不做"单模型假设"，配置新增字段不会丢。
5. **`register` 判据用 ownerTag 而非判空**：`register` 归属不符时**不返回 null** 而是原样返回别人的记录，判空会把别人的格当自己登记成功（A12 两封均强调，我按源码核对一致）。
6. **视觉刷新必须先于 `register`**：`register` 会新建记录、其 `displays` 为空，旧句柄就此从记录脱落 → `release` 拿不到 → 包实体永久残留。已改为"存活句柄走 `updatePose/updateCollision/updateInteraction` + 变换/传送"，不重建。
7. **迁移必须换 `visualSource`**：`adoptLegacy` 把记录标为 `CRAFTENGINE`，而 `publish` 见 CRAFTENGINE 会拒挂视觉（防两层模型）。所以删旧根成功后**先 `release(cell, OWNER_TAG)` 再 `publish`（PLUGIN_PACKET）**，否则"迁移成功但世界里什么都没有"。
8. **迁移幂等只认 `PLUGIN_PACKET`**：上次在 adopt 之后、发布之前中断会留下 `owner=preserve` 但 `visualSource=CRAFTENGINE` 的记录；若按 ownerTag 判"已迁移"就会永久缺视觉。改为可重入修复。
9. **拆除以回读为准**：`CraftEngineBlocks.remove` 是"是自定义方块就 removeBlock 并无条件 return true"，返回值不可信（A2/A4 有实证）→ 移除后必须再 `probeCarrierId` 断言为 null；桌布则断言该格仍可替换。
10. **落点按原版放置语义**：命中方块可替换则用它，否则用**命中面相邻格**（右键点桌面顶面 → 桌上那格），SELF/未命中方块明确失败。否则"往桌上铺桌布"会恒 `Occupied`。
11. **不凭不存在的入站拦截 API**：放置/拆除/点击全走 Bukkit 常规事件 + 本模块显式入口与自有射线数学。

---

## 3. 供 A12 接线的持久身份合同（已单独 Send，以最新一封为准）

- 初始化：`PreserveCatalog.install(PreserveCatalog.load(plugin, logger))`；停用 `uninstall()`。
- 放置（**预览与放置同源**）：
  - 预览阶段 `val r = PreserveCarrier.resolve(player, heldCeId)`；
  - 放置阶段 `PreserveCarrier.placeResolved(world, r, now)` —— **同一个 `r`**，从结构上排除"预览在这、落到那"；
  - 无预览快照的链路用 `placeFromPreview(player, world, heldCeId, now)`（内部即 resolve + placeResolved）。
  - **只有 `Placed(cell)` 才扣物品**；`Occupied/NotRegistered/VisualUnavailable/Refused/WrongThread` 一律世界零改动（或已按原方块快照回滚），且都带 `reason`。
- 拆除：`breakAt(world,x,y,z,drop)` —— `drop=true` 时**唯一掉落点**在模块内；失败保留原物；`CRAFTENGINE` 旧根记录返回 `NotOurs`。
- 点击：`clickAt(world, block)`（48 件有载体）/ `tableclothAt(world,x,y,z)`（桌布谓词，可直接喂 `AimTrace`）/ `rayClick(player)`（桌布精确盒命中，含遮挡与距离）。
- 生命周期：`retractChunk(world,cx,cz)`（**只摘视觉、保留身份**）/ `retractWorldVisuals(world)`（世界卸载同语义）/ `restoreChunk(world,cx,cz,PreserveCatalog.current)`。
- 迁移：`PreserveMigration.apply(world,x,y,z,entity,store)`，`store: PreserveMigration.ClaimStore`。

### P4-B1 修复：区块卸载不得删除 Host 持久身份

**缺陷**：`retractChunk` 早前复用 `retract` → `PacketFurnitureHost.release(cell, OWNER_TAG)`，把记录从 `byCell` 删掉。零碰撞装饰（桌布 19 + 窗 14 + 栅栏 3 = 36 件）世界里无方块无实体，**Host 记录就是唯一身份**，于是：
`区块卸载 → 记录被删 → export() 不再导出 → 正常关服重启 → restoreChunk 找不到 → 永久消失`（且无报错）。

**最终实现**（接入 r18-impl-packet 的 `detachDisplays(cell, expectOwnerTag): List<VirtualDisplay>`）：
1. **以 `records()` 为权威**遍历本 owner 且 `visualSource == PLUGIN_PACKET` 的目标区块记录
   —— 只遍历 `live` 会漏掉"Host 有成员但 live 缺句柄"的记录，那些成员将永久残留客户端；
2. 每格 `detachDisplays(cell, OWNER_TAG)` 一次摘下**全部成员**（只清 `displays`，记录/姿态/归属/持久字段全保留）；
3. 每格额外 `live.remove(key)` 并摘掉该句柄 —— **`remove()` 幂等不等于可以漏摘**；
4. 最后清理 `live` 里该区块/该世界**已无 Host 记录**的孤儿句柄（纯视觉释放）；
5. 全部句柄按**引用相等**（`IdentityHashMap`）去重，**最多 `remove()` 一次**；
6. 摘除失败只记 warning（"记录已保留，重新加载会按记录复建"），**不导致身份丢失**。

**边界**：真正拆除仍走 `retract` → `release`（`release` 即使无成员也会删记录）；卸载路径**零 `release` 调用**（已用 awk 区间扫描确认）。

**world 卸载同根问题**：`VirtualCleanupListener.onWorldUnload` 原调 `PacketFurnitureHost.releaseWorld(world)`（删该世界全部记录）→ `/reload`、多世界切换后 `save` 时已不在 → 同样丢 36 件。已提供 `PreserveDisplay.retractWorldVisuals(world)` 并 Send 给 resource（其独占该文件）替换调用。停服路径本身安全（`save` 在 `clear` 之前）。

### 本轮按父级裁决修正的 8 条

1. **已有托管同格（即使同 owner）不再覆盖**：`placeResolved` 首步 `lookup(cell) != null → Occupied`，载体方块已是同 id 也判占用；幂等只走 `PreserveDisplay.Mode.REPAIR`（区块复建/迁移收尾），玩家放置永远走 `NEW`。
2. **真实 variant / 朝向进视觉**：`resolve` 用 `entry.soleVariant()`（多变体返回 `null` 不猜），yaw = `quantizeYaw(player.yaw)`；迁移改为读旧家具 `location().yaw`，**读不到即失败**，不默认 0°。
3. **落点只有一个来源**：`placeFromPreview` 内部就是 `resolve + placeResolved`，不再二次射线。
4. **载体回滚保留原方块**：放置前快照 `block.blockData`（含含水/水等状态），失败按快照恢复；不再一律写空气。快照缺失才退回空气并告警。
5. **失败只清本次新建记录**：`releaseIfOwned` 仅在 `Mode.NEW && existingBefore == null` 时释放。
6. **完整消费配置字段**：新增解析并消费 `position`（进**实体坐标**，不混进 `Transformation`），连同 `translation`/`scale`/`rotation`/`display_transform`/`billboard`/`shadow_*` 全部生效，另加整体 yaw（`Ry(-yaw) · 元素旋转`，`position` 随 yaw 旋转）。**`raw` 只是留档，不作为"已消费"的证据**。
7. **桌布射线三约束**：只认 `ownerTag==preserve` 且 `visualSource==PLUGIN_PACKET`；加**遮挡判定**（不晚于实体方块命中点）；距离上限 4.5；内部归一化方向并返回**真实距离**。
8. **不复用旧 CRAFTENGINE 记录**：`publish` 在 `REPAIR` 下也拒绝 `CRAFTENGINE`；`restoreChunk` 只处理 `PLUGIN_PACKET`；`breakAt` 对 `CRAFTENGINE` 记录返回 `NotOurs`。

### 实测配置字段（决定上表口径）

全库家具元素真实字段统计：`type/item/display_transform/billboard/translation` 各 468，`rotation` 209，`position` 74，`shadow_*` 5；**不存在** `scale` 与 `item_transform` 字段（本包的"物品变换"就是 `display_transform`）。变体真实取值含 `ground`(272)/`wall`(46)/`ceiling`(46) —— 说明变体不可默认成 ground；本轮 67 件经逐项核对**全部只有 `ground`**。

---

## 4. 已做的静态证据（**没有**测试运行结果）

1. **真实配置逐项解析**：67 = 16+16+16+19；逐族 `translation`/`hitbox`/`scale` 与配置完全一致；48 件载体在 `carriers.yml` 中 `state.transparent: true` + `auto_state.id: transparent`；19 件桌布**不在** `carriers.yml`。
2. **跨文件重复定义**：先出现者生效且记入 `lastConflicts`（不会静默覆盖）。
3. **纯几何/射线**：整格盒映射；shulker `0.98`→`0.01..0.99`、`1.0`→`0..1`；桌布碰撞为真空列表但点击盒非空；未配置 scale→1、未配置 rotation→单位四元数；射线正/背向/超距/平行/擦边五种情形。
4. **括号配平扫描**：5 个源文件 + 2 个测试文件 `braces=0 parens=0`，均正常结束于代码态（自写状态机扫描，跳过字符串/注释）。
5. **API 存在性核对**（逐条对源码，非记忆）：`PacketFurnitureHost.register/release/lookup/records/update*/addDisplay/declaresCraftEngineVisual/adoptLegacy/readLegacy`、`RotationVirtualSupport.createChunkBoundItem`、`VirtualEntityHub.requireAvailable/unavailableReason`、`CraftEngineBlocks.byId/place(Location,Key,Boolean)/isCustomBlock/getCustomBlockState/remove`、`CraftEngineFurniture.byId/getLoadedFurnitureByMetaEntity`、`RegionDispatcher.ownsCurrentThread/runAtSmart`。
6. **第二批 17 件的静态断言**（`PreserveCatalogTest`）：
   - 逐项真实配置核对：单 `ground` 变体、单 `item_display`、`display_transform: none`、`billboard: fixed`、元素与 `settings.item` 均为自身、唯一命中框是 `interaction` 1×1；
   - `translation` 逐族核对：窗 `0,0.5,0`（14 件）、栅栏 `0,0.5,-0.0312`（3 件）；
   - 零碰撞 ⇒ `carrierBlockId == null`，且 17 件在 `blocks/carriers.yml` 中命中 **0**；
   - `copycat_bars` 被 `EXCLUDED_IDS` 排除，`copycat_base/panel/step` 不被任何家族吞掉；
   - 白名单恰好 17 项，且每项都在真实配置里存在（防"写了不存在的 id"造成假绿）；
   - 合并计数 84 = 16+16+16+19+14+3，用真实配置独立复算一致。

> **明确未证明**：编译通过、单测通过、实机行为。本轮授权禁止构建与运行，上述均为静态证据，**不能**当成"测试已通过"。

---

## 5. 尚未涵盖（不得当作已完成）

1. **桌布 item 改造已完成；窗/栅栏 17 件待 A5 落地**：
   - 桌布 19 件：A5 已把 `items/logistics_items.yml` 里 `create:*_table_cloth` 的 `behavior:` 移除（我实读确认，现为普通物品）。
   - 窗 14 + 栅栏 3：item **仍是 `furniture_item`**，玩家右键目前仍由 CE 造真实家具根。A12 的右键分派已实读确认就位（`familyOf != null → placeFromPreview`，fail-closed，只有 `Placed` 扣物品），所以 **A5 已获准落地这 17 件的 behavior 移除**；落地前不得标成"已零根"。
2. **未接线即不可用**：`install`、右键路由、`retractChunk`/`restoreChunk` 的区块事件、`carrier-claims.yml` 均由 A12 落地（已实读确认存在并覆盖新家族）。
3. **座椅"坐"、工具箱/邮箱"存"不实现**：原代码 `SeatBehavior`/`StorageBehavior` 为空实现，本轮不虚构新增功能，只做放置/拆除/掉落/命中/朝向。
4. **84 件之外，其余家具一律未迁移**（**本轮 ≠ 全 P4**）：
   - `generated.yml` 里还有 **194 条仍定义着 `item_display` 元素的家具**，其中 **25 个 id 属"新放置已换方块、旧存量仍是真根"**（cogwheel/shaft/gearbox/millstone/press/basin/blaze_burner/mechanical_arm/depot/chute…）—— 这些**必须**在 P4 清理，不能因为"新放置不走家具"就跳过；
     > **口径更正（两次同源错误，已统一）**：**"零碰撞"和"有无 `item_display` 元素"都不等于"有无真实根"**。
     > CE 的家具根是 `BukkitFurnitureManager` 用 `spawnEntity(..., ItemDisplay, ...)` **无条件**创建的
     > meta 实体（`restoreFurnitureFromEntity(ItemDisplay)` 为反证），只要该 id 仍注册为 `furniture`
     > 定义，放置时就会造根，与碰撞类型、展示元素数量**都无关**。
     > 所以：194 是**定义条数**不是活实体数；窗/栅栏虽零碰撞、无方块，**旧存量同样有真实根**，
     > 两阶段保留同样适用（A5 已裁决：原地留在 `generated.yml`，撤销 = 删这 17 个条目）。
   - 另有 66 条真实根存量分散在兼容层与独立文件：`legacy_sail_compat.yml`(17)、`legacy_carrier_compat.yml`(48)、`furniture/belt.yml`(1)；
   - 上述**全部不在本轮 84 项内**，我未清理、未计入、**不宣称已清理**。
5. 6 条家具**没有展示元素、只有碰撞箱**（`crushing_wheel`、`flywheel`、`gantry_shaft`、`large_water_wheel`、`turntable`、`water_wheel`），也不在本轮范围。
   注意：**它们没有展示元素，但同样有真实 meta 根**（见上条口径更正），所以"看不到模型"不等于"没有根需要清理"。
6. **`copycat_bars` 及 `copycat_base/panel/step` 明确排除**：复制外观工具件，本轮不做复制功能，也不把它们划进装饰家具。
6. **`rotation` 分支未被任何真实配置验证**：67 件都没有 `rotation`；`PreserveGeometry.rotationOf` 的轴序/符号是推断，遇配置带 `rotation` 会**告警一次**要求回 CE 源码核对，不静默当作已证实。
6. **`interaction` 命中框的 `position` 原点口径**：按"相对方块中心、水平居中展开"实现。本批次 `position 0,0,0 / width 1 / height 1` 使两种读数（中心/最小角）重合，故对本批无风险；出现非整格命中框时必须回 CE 源码核对。
7. **未加载区块不算完成**：门禁与存量计数归 A12；本模块不做任何"扫不到就认为清零"的判断。

---

## 6. 用户验收建议（需用户自行构建后执行）

1. 构建后在隔离世界放一件座椅/工具箱/邮箱：脚下应为整格顶面、不窒息、不挡视线，看得见模型且**没有**第二层重影。
2. 同一格 `F3+G` 观察实体列表：不应出现本插件的 `ItemDisplay`/`Interaction`/`Shulker` 真实实体（视觉应为纯包）。
3. 右键桌面顶面铺桌布（待 A12/A5 收口后）：应落在桌上那格；站上桌布区域**不应**被挡住（零碰撞）。
4. 拆座椅：掉落 `create:<color>_seat` **一份**，不出现透明方块残留；拆桌布：掉落身份物品，格子恢复空气。
5. 重启服务器后：桌布与座椅的模型应自动恢复（`restoreChunk`），无残影、无缺件。
6. `furniture-host.yml` 中 `owner: preserve` 的记录应只包含实际放置的格；被玩家拆掉/覆盖的格在区块加载后应被自动清理而不是留下幽灵模型。
