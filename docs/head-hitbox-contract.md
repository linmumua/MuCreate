# 传动件改为"CE 托管的透明方块 + 展示实体渲染"契约（多 agent 共用）

作者：linmumua

## 用户要求（最新口径，替代之前的"隐形玩家头颅"方案）
1. 传动件由 CraftEngine 托管为**自定义方块**：使用固定状态，`transparent: true` 清空方块自身的模型。碰撞、选中边框、左右键、破坏都由这个真实方块提供。
2. 外观全部由展示实体渲染：转动部分由 BetterModel 显示（已有）；静态外壳由插件的 ItemDisplay 显示（CasingDisplay），因为外壳要按轴向摆放，CE 的单状态 `entity_renderer` 无法表达朝向。
3. 不再为传动件放置 CE 家具，物品改为 `block_item` 放置行为。
4. 大齿轮和小齿轮要能正确啮合。手持大齿轮对准小齿轮时（反过来也一样），要预览 Create 式的啮合落点，并显示边框。
5. 修复传动杆端面贴图为空的问题。

## 方块状态口径（batch1-ce 负责核实并落地）
- 所有传动件共用同一个透明原版状态：`auto_state: { type: <组>, id: transparent }` 加上 `transparent: true`。
- **组的选择要求**：完整方块的碰撞箱和选中框；**不遮挡**相邻方块的面，否则相邻方块的面会被剔除、出现透视；不阻断光照，或者展示实体能自带亮度。候选是 leaves 系列（不含水的那组）。要用 CE 26.10 的实际行为核实：树叶会不会腐烂、会不会被剪刀剪、走路的声音，并用 settings 覆盖成合适的值。
- 如果 CE 支持把碰撞箱或选中框改小（头颅大小），一并评估。不支持的话就用整格。

## 分工与文件归属（只改自己的文件；需要别人改的，用 Send 给对方说明具体位置）
| agent | 职责 | 文件 |
|---|---|---|
| batch1-ce | 传动件改为 CE 方块，物品改为 block_item，掉落、硬度、音效；状态组的选择 | tools/gen_ce_config.py、craftengine/、CE 相关测试 |
| batch1-kotlin | 方块放置、破坏、交互流程（CE 方块事件或 Bukkit 事件）登记锚点并接入网络；去掉家具路径；外壳 CasingDisplay 的生命周期（放置、破坏、区块加载/卸载、重载）；旧家具锚点的兼容 | listener/*、placement/FurniturePlacer.kt、model/TrackerRegistry.kt、MuCreatePlugin.kt |
| planb-display | CasingDisplay：静态外壳 ItemDisplay，姿态与原 CE 家具元素一致 | 新建 rotation/display/CasingDisplay*.kt |
| crank-decel | 大小齿轮啮合（判定按 Create 的 isLargeToSmallCog 等规则，加上相位偏移） | model/RotationDrive.kt、gear/GearKinematics.kt、gear/PlacementRules.kt 及对应测试 |
| place-helper | Create 式放置助手、预览、边框 | 新建 placement/PlacementHelper.kt、preview/*、placement/AimTrace.kt、placement/PlacementGuide.kt |
| batch1-models | 传动杆端面缺面；检查所有模型的缺面 | tools/、models/ |

## 共用接口
- `PlacementHelper.resolve(...)`（place-helper 提供，纯函数）：输入手持部件、瞄准结果、玩家朝向，返回落点、轴向、clip 和点击面。预览和实际放置都只调用它，保证两边一致。
- `CasingDisplay.spawn(world, x, y, z, item, pose)` / `remove()`（planb-display 提供）。外壳物品用 CE 物品 `create:<id>_casing`。
- Folia：所有方块和实体操作都在所在区域的线程上执行。

## 验证
每个 agent 只跑与自己相关的测试（`--tests`）。共用 Gradle 被锁住时等待。全量构建和部署由主 agent 统一完成。
