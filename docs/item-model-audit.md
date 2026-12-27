# 物品图标模型审计

由 `python tools/audit_item_models.py` 生成。图标模型 = items yml 中 `minecraft:model.path`，或 `minecraft:select` 的 `fallback`（`when: none` 为家具世界内显示，不参与审计）。

物品总数：502

| 分类 | 含义 | 数量 |
|---|---|---|
| MISSING | 元素数少于原版 item 模型（缺件） | 1 |
| LOADER | 链路含 neoforge loader | 0 |
| RANGE | 元素坐标超出 -16..32 | 0 |
| NOGUI | 无 display.gui | 12 |
| NOMODEL | 模型不存在/解析失败 | 0 |
| NOTEX | 贴图缺失/变量未解析 | 0 |
| DUPID | ID 重复定义 | 0 |

## MISSING

| 物品 | 文件 | 图标模型 | CE 元素 | 原版元素 | 原版模型 | 说明 |
|---|---|---|---|---|---|---|
| create:gearbox | components.yml | create:block/gearbox/block | 3 | 5 | create:block/gearbox/item | - |

## NOGUI

| 物品 | 文件 | 图标模型 | CE 元素 | 原版元素 | 原版模型 | 说明 |
|---|---|---|---|---|---|---|
| create:andesite_encased_cogwheel_casing | generated.yml | create:block/andesite_encased_cogwheel | 4 | None | - | - |
| create:andesite_encased_large_cogwheel_casing | generated.yml | create:block/andesite_encased_large_cogwheel | 2 | None | - | - |
| create:brass_encased_cogwheel_casing | generated.yml | create:block/brass_encased_cogwheel | 4 | None | - | - |
| create:brass_encased_large_cogwheel_casing | generated.yml | create:block/brass_encased_large_cogwheel | 2 | None | - | - |
| create:clockwork_bearing_casing | generated.yml | create:block/clockwork_bearing | 5 | None | - | - |
| create:hose_pulley_casing | generated.yml | create:block/hose_pulley/block | 11 | None | - | - |
| create:mechanical_bearing_casing | generated.yml | create:block/mechanical_bearing | 5 | None | - | - |
| create:mechanical_press_casing | generated.yml | create:block/mechanical_press/block | 4 | None | - | - |
| create:mechanical_roller_casing | kinetic.yml | create:block/mechanical_roller/block | 1 | None | - | - |
| create:rope_pulley_casing | generated.yml | create:block/rope_pulley/block | 14 | None | - | - |
| create:weighted_ejector_casing | generated.yml | create:block/weighted_ejector/block | 8 | None | - | - |
| create:windmill_bearing_casing | generated.yml | create:block/windmill_bearing | 5 | None | - | - |

## 根因与修复记录（手写，随脚本输出）

### 根因
1. **图标用了家具外壳模型（缺件）**：为防止世界内重影，家具 item_display 用去掉转动件/门/指针的
   `block/*/block` 外壳；物品 `model.path` 直接复用了同一外壳，图标就少了零件。
   涉及 cuckoo_clock、mysterious_cuckoo_clock（缺门/指针 4 件）、gearbox（缺 2 根轴）、
   mechanical_roller（只剩整格外壳，缺滚筒）。
2. **上游 item 模型是 neoforge:obj，原版客户端不渲染**：CE 侧换成了体素/外壳替代品，但 radial_chassis
   的 `base` 只有上下 2 个面（侧面由 connected-texture 补），图标缺 4 个侧面；blaze_burner 的体素模型
   无 display.gui，GUI 用的是默认变换，与上游 `[30,315,0] ×0.7` 不一致。
3. GUI 裁剪不是原因：CE 26.8 `oversized_in_gui` 默认 true；全部元素坐标都在 -16..32 内（RANGE=0）。

### 修复方式
- 物品改为 `minecraft:select` + `display_context`：`when: none`（家具 item_display，`display_transform: none`）
  仍指向原外壳模型，世界内显示不变；`fallback`（GUI/手持/掉落）指向新的 `create:item/<id>`。
- 新增 `models/item/cuckoo_clock.json`（parent 上游完整 `block/cuckoo_clock/item`，14 元素）、
  `mechanical_roller.json`（parent 体素化完整 `create_mechanical_roller_item` + 上游 display）、
  `radial_chassis.json`（与上游一致：`block/cube_column` + end/side）、
  `blaze_burner.json`（体素模型 + 上游 display.gui）、`gearbox.json`（parent `block/gearbox/item`，5 元素）。

### 未改
- **gearbox**：物品定义在 `items/components.yml`（本任务不可改）。模型 `create:item/gearbox` 已就绪，
  需主代理把 model 改为 select（none → `create:block/gearbox/block`，fallback → `create:item/gearbox`）。
  注意 `KineticCasingCEConfigTest.encasedShowCasingOnly` 直接读 `model.path`，改成 select 后需同步测试
  （读 `cases[none].model.path`）。
- **NOGUI 的 `*_casing` 承载物品**：无 behavior、不进分类，只给家具 `display_transform: none` 用，
  不在创造栏出现，按设计不加 GUI 变换。
