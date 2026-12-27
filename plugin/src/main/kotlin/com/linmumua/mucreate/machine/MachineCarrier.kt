package com.linmumua.mucreate.machine

import com.linmumua.mucreate.machine.logistics.BPos
import com.linmumua.mucreate.machine.logistics.LogisticsStore
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.persistence.PersistentDataType

/**
 * 五台「生产/消费机械件」的载体契约：**本批唯一**的 id 白名单、基座外观参数、朝向口径。
 *
 * ## 这批为什么只认 5 个 id
 *
 * 全包里 `behavior.type == furniture_item` 且**没有原生方块**的 id 有 126 个，其中真正带
 * 插件业务逻辑的只有这 5 台（`BasinStore` / `BlazeBurnerStore` / `LogisticsStore` 有数据面）。
 * 其余（漏斗/储罐/板条箱/绳索/巧克力/蜂蜜）**不在本批**：它们的业务要么是空实现、要么是纯装饰，
 * 把它们混进来只会让"我改的是哪几台"说不清。白名单**显式列举**而不按后缀匹配，理由同
 * `PreserveCatalog.EXPLICIT_ZERO_COLLISION`：`*_chute` 之类后缀将来可能被别的件命中。
 *
 * ## 载体方块 = 与旧家具命中框逐格等价
 *
 * 这 5 台的旧 CE 家具命中框在配置里**逐字相同**：
 * `type: shulker / position: 0,0,0 / direction: up / scale: 1.0 / blocks_building: true`。
 * 按 CE 的 `ShulkerFurnitureHitboxConfig`（box 的 y 从 0 到 `scale`），那就是
 * **(0,0,0) → (1,1,1) 的整格**。所以"透明整格 CE 方块"是**等价替换**，
 * 既不能做成半格、也不能再叠加插件碰撞盒（否则玩家会撞到两层、或撞到空气）。
 *
 * ## 朝向必须由插件保管
 *
 * 旧家具的 yaw 来自 CE 家具实例（`furniture.location().yaw`）。方块状态里没有朝向，
 * 而物品规则是 `rotation: four`（四向），所以 yaw **必须持久化**，否则重进世界后
 * 五台全部朝 0°。取整口径与既有家具放置**同一套**：`FurniturePlacementPlan.snapYaw`，
 * 且地面变体的 CE yaw = `snapYaw(玩家 yaw + 180°)`（见 [groundYaw]）。
 *
 * @author linmumua
 */
object MachineCarrier {

    /** 命名空间（与 CE 包 / 家具 id 一致）。 */
    const val NS: String = "create"

    const val BASIN: String = "basin"
    const val BLAZE_BURNER: String = "blaze_burner"
    const val CHUTE: String = "chute"
    const val DEPOT: String = "depot"
    const val MECHANICAL_ARM: String = "mechanical_arm"

    /** 本批处理的 5 台（顺序即诊断输出顺序）。 */
    val IDS: Set<String> = linkedSetOf(BASIN, BLAZE_BURNER, CHUTE, DEPOT, MECHANICAL_ARM)

    /** 该 id 是否属于本批。 */
    fun isMachine(id: String?): Boolean = id != null && id.substringAfter(':') in IDS

    /**
     * CE 方块 id（`create:xxx` 或 `xxx`）→ 本批的裸 id；不属于本批返回 `null`。
     *
     * 只认 `create` 命名空间：别的插件的同名方块不该被这里接管。
     */
    fun machineIdOf(blockId: String?): String? {
        if (blockId == null) return null
        val ns = blockId.substringBefore(':', "")
        if (ns.isNotEmpty() && ns != NS) return null
        val bare = blockId.substringAfter(':')
        return if (bare in IDS) bare else null
    }

    /** 载体方块 id（与家具同名，这是父代理裁决的"优先同名"口径）。 */
    fun carrierId(bare: String): String = "$NS:$bare"

    /**
     * 底座展示实体的锚点在格内的位置（相对格最小角，单位格）。
     *
     * | 轴 | 值 | 依据 |
     * |---|---|---|
     * | X / Z | 0.5 | 方块水平中心，模型 0..16 像素因此正好铺满该格 |
     * | Y | **0.0** | **格底面中心** |
     *
     * ## Y 为什么是格底面，不是方块中心
     *
     * CE 家具元素的**原点在格的底中心**（X/Z 取中心、Y 取格底），这是本仓已按 CE 字节码
     * 核对过的既有口径，见 `PreserveGeometry` 的 `boxOf` 注释：
     * 「家具原点在格的底中心，X/Z 加 BLOCK_CENTER，**Y 直接取 `position.y`** ——
     * 给 Y 加 0.5 会让本批 67 件全部抬高半格」。传送带载体同样是
     * `Location(world, cell.x + 0.5, cell.y, cell.z + 0.5)`（见 `BeltVisuals`）。
     *
     * [Base.translationY] 那些数值是照 CE 家具配置逐字抄来的（= `(8 - 模型minY)/16`），
     * 只有锚点取格底面时它们才让模型**底面落在格底**。两处独立标定：
     * 1. `depot`：台面顶 13px → 世界 13/16 = 0.8125，而 `DepotDisplayMath.SURFACE_Y`
     *    把摆放物品放在同一高度（用户已实机确认"物品摆在台面上"）；
     * 2. `blaze_burner`：模型 `minY = -0.5px` → `translationY = 0.53125`，
     *    锚点取 0.0 时底面正好 0.0；取 0.5 时底面会浮到 0.5。
     *
     * 锚点取方块中心会让五台底座视觉整体抬高半格：动力臂的底座铜板（模型 0..6px）
     * 会从 0..0.375 抬到 0.5..0.875，正好压进 `ArmAnimator` 的底座关节
     * （Joint 1 = 0.625..0.875），表现为"铜板嵌在关节里、格底空半格"。
     */
    const val ANCHOR_Y: Double = 0.0

    /**
     * 模型像素 → 该像素在格内的世界 Y（相对格最小角，单位格）。
     *
     * 渲染式：`world = ANCHOR_Y + translationY + (px / 16 - 0.5)`
     * （`ItemDisplayTransform.NONE` 把模型 0..16 像素铺成实体锚点 ±0.5 格，
     * 与 `SpinLayerDisplay.entityCenter` 的注释同一口径）。
     *
     * 本函数是"底座视觉落在哪"的唯一算式：单测用它钉住
     * 「模型底面必须正好落在格底」以及「底座板不得与关节重叠」。
     */
    fun modelPixelWorldY(translationY: Double, px: Double): Double =
        ANCHOR_Y + translationY + (px / 16.0 - 0.5)

    /**
     * 基座（静态外观）的参数。
     *
     * @param itemId 展示实体要渲染的 CE 物品 id（**不是**方块 id 时就照原配置写）
     * @param translationY 模型相对实体原点的 Y 平移（单位格，CE 口径
     *        `(模型像素 - 8) / 16 + translation`；配合 [ANCHOR_Y] 让模型底面落在格底）
     * @param lightLevel 非空时锁定方块/天空亮度（见 `VirtualDisplay.brightness`）；
     *        只有燃烧室需要，理由见 [baseOf] 内注释
     */
    data class Base(
        val itemId: String,
        val translationY: Double,
        val lightLevel: Int? = null,
    )

    /**
     * 逐台的基座参数（**逐字取自旧家具配置的元素段**，不是猜的）。
     *
     * | id | element item | translation.y | 备注 |
     * |---|---|---|---|
     * | basin | `create:basin` | 0.5 | 模型 `block/basin/block`，Y 0→1.0 |
     * | blast_burner | `create:blaze_campfire_display` | 0.53125 | 模型包围盒 minY = -0.5 像素，`(8-(-0.5))/16` |
     * | chute | `create:chute` | 0.5 | 模型 Y 0→1.0 |
     * | depot | `create:depot` | 0.5 | 模型 Y 0→0.8125（台面板顶） |
     * | mechanical_arm | `create:mechanical_arm_plate` | 0.5 | **只画底座板** |
     *
     * ## 这串 `translation.y` 必须和 [ANCHOR_Y] 成对使用
     *
     * 下表右列的"模型 Y 0→1.0"之类都是**相对格底的世界高度**，前提是展示实体锚点取
     * [ANCHOR_Y]（格底中心）。把锚点换成方块中心，五台会整体抬高半格：`depot` 台面顶会从
     * 0.8125 变 1.3125（摆放物品会陷进台板），`mechanical_arm` 的铜板会压进底座关节。
     * 换算统一走 [modelPixelWorldY]，不要各写一份。
     *
     * ### 燃烧室的两个特例
     *
     * 1. **亮度**：旧配置写了 `brightness: {block_light: 15, sky_light: 15}`。`item_display` 默认
     *    跟随世界光照，夜里整台会被压暗（笼子糊成黑框）。本批在包侧照锁 15/15。
     * 2. **展示 item 不是家具物品**：用 `create_blaze_campfire_display`（38 面片笼子 + 4 面片火焰）。
     *    用 `create:blaze_burner` 会画出 GUI/手持图标，用 `create_blaze_cage` 会与笼子几何重合 z-fighting。
     *
     * ### 机械臂为什么只画 plate
     *
     * `create:mechanical_arm` 的物品模型是**整台臂**（`models/block/mechanical_arm/item.json`，
     * Y −1.0→0.84375）。五个关节由 `ArmAnimator` 逐个驱动，静态整臂只会变成"不会转的机械臂"。
     * 底座那 16×6×16 的铜板是 `block.json` 里唯一的 `Base` 元素（Y 0→0.375），由本类画。
     * 该口径已被 `MechanicalArmFurnitureTest` 钉住，不得改回整臂。
     */
    fun baseOf(bare: String): Base? = when (bare) {
        BASIN -> Base("$NS:basin", 0.5)
        BLAZE_BURNER -> Base("$NS:blaze_campfire_display", 0.53125, lightLevel = 15)
        CHUTE -> Base("$NS:chute", 0.5)
        DEPOT -> Base("$NS:depot", 0.5)
        MECHANICAL_ARM -> Base("$NS:mechanical_arm_plate", 0.5)
        else -> null
    }

    /**
     * 地面变体的朝向：CE 家具口径 = `snapYaw(玩家 yaw + 180°)`。
     *
     * 与 [FurniturePlacementPlan] 里 `GROUND -> CePose(..., snapYaw(playerYaw + 180f))` 同源
     * —— 这里**不另造一套取整**，否则基座会比旧家具多转半格（90°）。
     */
    fun groundYaw(playerYaw: Float): Float = FurniturePlacementPlan.snapYaw(playerYaw + 180f)

    /**
     * 该格的底座展示实体锚点：X/Z 取方块水平中心，Y 取 [ANCHOR_Y]（格底面）。
     *
     * 单一来源：`MachineBaseDisplay` 必须用它建实体，不要自己拼 `+ 0.5`
     * —— 那会让五台底座整体抬高半格（理由见 [ANCHOR_Y] 的注释）。
     */
    fun anchorLocation(world: World, x: Int, y: Int, z: Int): org.bukkit.Location =
        org.bukkit.Location(world, x + 0.5, y + ANCHOR_Y, z + 0.5)

    /**
     * 结构 id（可能带 `_part` 后缀之类）→ 本批 id。
     *
     * 本批 5 台都不是多部件结构，这里只为与 `BlockPlacement.partId` 的口径对齐：
     * 直接复用 [machineIdOf]，不做任何后缀裁剪（裁了反而会把 `mechanical_arm_x` 误认成机械臂）。
     */
    fun machineIdOfBlock(block: Block): String? = machineIdOf(carrierIdAt(block))

    /**
     * 该格的 CE 自定义方块 id（`create:xxx`）；不是 CE 方块返回 `null`。
     *
     * **只认 CE 自己的记录**（`CraftEngineBlocks.isCustomBlock` + `getCustomBlockState`），
     * 一块恰好长得像的原版方块不算数 —— 与 `PreserveCarrier.probeCarrierId` 同口径。
     */
    fun carrierIdAt(block: Block): String? {
        if (!runCatching { CraftEngineBlocks.isCustomBlock(block) }.getOrDefault(false)) return null
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(block) }.getOrNull() ?: return null
        val id = runCatching { state.owner().value().id() }.getOrNull() ?: return null
        return "${id.namespace()}:${id.value()}"
    }

    /** 该格是否本批的载体方块（世界事实，不信任任何登记）。 */
    fun isCarrierAt(block: Block): Boolean = machineIdOf(carrierIdAt(block)) != null
}

/**
 * 五台机械件的**持久朝向**：按父代理裁决沿既有介质分流。
 *
 * | id | 介质 | 理由 |
 * |---|---|---|
 * | basin / blaze_burner | 区块 PDC（[MachineYawStore]） | 这两台的业务数据（库存 / 燃料）本来就在区块 PDC，同一介质同一线程约束 |
 * | chute / depot / mechanical_arm | `logistics.yml`（[LogisticsStore]） | 这三台的登记表本来就在 `logistics.yml`，不要为 yaw 再开第三份文件 |
 *
 * **不新开 `machine.yml`**：多一份文件就多一套加载/保存/并发约束，收益为零。
 *
 * 线程：PDC 是区域数据，[put] / [yawAt] / [clear] 都要求调用方已在拥有该区块的 region 线程上；
 * `logistics.yml` 侧是并发容器 + 去抖落盘（[LogisticsStore.markDirty]），可从任意线程调用。
 */
object MachinePose {

    /**
     * 只有这两台走区块 PDC。
     *
     * `internal` 而非 `private`：合同测试要能断言"哪台存在哪个介质"，
     * 这条路由就是父代理的裁决口径，写死在测试里比写死在注释里可靠。
     */
    internal val PDC_BACKED: Set<String> = setOf(MachineCarrier.BASIN, MachineCarrier.BLAZE_BURNER)

    /** 写入朝向（放置时调用）。 */
    fun put(world: World, x: Int, y: Int, z: Int, bare: String, yaw: Float) {
        val snapped = FurniturePlacementPlan.snapYaw(yaw)
        if (bare in PDC_BACKED) {
            MachineYawStore.put(world, x, y, z, snapped)
        } else {
            LogisticsStore.putMachineYaw(BPos(world.name, x, y, z), snapped)
        }
    }

    /**
     * 读朝向；**读不到就是读不到**，返回 `null` 而不是默认 0°。
     *
     * 调用方（恢复链）拿到 `null` 必须"保留身份、跳过重建并告警"，不得拿 0° 顶上：
     * 朝向错了在实机上只表现为"机器反着装"，没有日志几乎无法定位。
     */
    fun yawAt(world: World, x: Int, y: Int, z: Int, bare: String): Float? =
        if (bare in PDC_BACKED) {
            MachineYawStore.yawAt(world, x, y, z)
        } else {
            LogisticsStore.machineYawAt(BPos(world.name, x, y, z))
        }

    /** 拆除时清掉朝向，避免同格重放继承旧朝向。 */
    fun clear(world: World, x: Int, y: Int, z: Int, bare: String) {
        if (bare in PDC_BACKED) {
            MachineYawStore.clear(world, x, y, z)
        } else {
            LogisticsStore.clearMachineYaw(BPos(world.name, x, y, z))
        }
    }
}

/**
 * basin / blaze_burner 的朝向：存进所在**区块的 PDC**（口径同 `BasinStore` / `BlazeBurnerStore`）。
 *
 * 键格式 `mucreate:machine_yaw_<x>_<y>_<z>`（负号换成 `n`，与既有 PDC 键一致，避免解析歧义）。
 * 单独一个键而不是塞进 `basin_*` / `burner_*` 的值里：
 * - `basin_*` 的值是 `BYTE_ARRAY`（物品序列化）、`burner_*` 是 `LONG_ARRAY`（燃料三连），
 *   改它们的布局就要写迁移代码，而本批的目标是**不改既有 schema**；
 * - 独立键缺省即"没有 yaw"，天然向后兼容（旧存档没有这个键 → 恢复链跳过并告警，不误改身份）。
 */
object MachineYawStore {

    private const val NAMESPACE = "mucreate"
    private const val PREFIX = "machine_yaw_"

    private fun key(x: Int, y: Int, z: Int): NamespacedKey =
        NamespacedKey(NAMESPACE, "$PREFIX${x}_${y}_${z}".replace('-', 'n'))

    private fun pdcOf(world: World, x: Int, z: Int) =
        world.getChunkAt(x shr 4, z shr 4).persistentDataContainer

    /** 读朝向；没有记录返回 `null`。 */
    fun yawAt(world: World, x: Int, y: Int, z: Int): Float? =
        runCatching { pdcOf(world, x, z).get(key(x, y, z), PersistentDataType.FLOAT) }.getOrNull()

    /** 写朝向（已是同一值则不写，避免每次放置都标记区块脏）。 */
    fun put(world: World, x: Int, y: Int, z: Int, yaw: Float) {
        if (yawAt(world, x, y, z) == yaw) return
        runCatching { pdcOf(world, x, z).set(key(x, y, z), PersistentDataType.FLOAT, yaw) }
    }

    fun clear(world: World, x: Int, y: Int, z: Int) {
        runCatching { pdcOf(world, x, z).remove(key(x, y, z)) }
    }
}
