package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

/**
 * 保留家具的**事务层**：放置、拆除、点击，以及零碰撞装饰的「持久位置 + 射线」。
 *
 * ## 两类家具的两条完全不同的路
 *
 * | 家族 | 世界里有什么 | 碰撞来源 | 身份来源 |
 * |---|---|---|---|
 * | 座椅/工具箱/邮箱（48） | CE 载体方块（`create:<id>`，透明真实状态） | **方块本身**（整格 1×1×1） | 网格里的方块 |
 * | 桌布（19） | **什么都没有** | **零** | 托管层的持久记录 |
 * | 窗户（14）/ 栅栏（3） | **什么都没有** | **零** | 托管层的持久记录 |
 *
 * 后两类合计 36 件走同一条零碰撞路径；差异只在模型与 `translation`（窗 `0,0.5,0`、
 * 栅栏 `0,0.5,-0.0312`、桌布 `0,1.125,0`），由配置解析提供，不在代码里分支。
 *
 * ## 零碰撞装饰为什么不放方块（用户明确禁止"整格碰撞偷换"）
 *
 * 它们在原配置里只有 `interaction` 命中框、**没有任何 AABB**。若为了"能点"而放一个整格
 * 碰撞方块，玩家就会被一块看不见的地板挡住 —— 那是把零碰撞家具换成整格障碍，不是保留。
 * 所以一律采用：**持久位置（托管层记录）+ 射线命中 + 纯包视觉**，世界里零实体零方块。
 *
 * ## 落点只有一个来源：`resolve`
 *
 * 预览与放置必须**共用同一个解析结果**，否则就会出现"预览在这、落到那"。
 * [resolve] 是唯一的落点/形态解析入口（目标格、变体、朝向、元素全在里面），
 * 预览（A7/A12）与放置（[placeFromPreview]、[placeResolved]）都调它。
 *
 * [placeFromPreview] 这个名字保留给"调用方还没有预览快照"的场景（例如命令或旧链路），
 * 它内部**就是** `resolve` + `placeResolved` 两步，与预览链完全同源。
 *
 * ## 放置绝不覆盖已有家具
 *
 * 该格已有**任何** Host 记录（哪怕 ownerTag 也是 `preserve`）一律 [PlaceResult.Occupied]：
 * 覆盖会让上一件的视觉句柄与掉落归属一起丢失，而且调用方随后还会**再扣一次物品**。
 * 幂等修复（区块复建、迁移收尾）走 [PreserveDisplay.Mode.REPAIR]，不经过这里。
 *
 * ## 事务性：任何一步失败都不许"半放置"
 *
 * 放置前先快照该格原方块（**连水/水logged 等状态一起**），失败时按快照恢复，
 * 而不是一律写成空气 —— 否则"放在水里失败"会顺手把玩家的水变成空气。
 *
 * @author linmumua
 */
object PreserveCarrier {

    /** 在 [PacketFurnitureHost] 里的所有权标记（与视觉层同一标记）。 */
    const val OWNER_TAG: String = PreserveDisplay.OWNER_TAG

    /** 射线交互的最大距离（格）。与原版 4.5 格交互距离同量级。 */
    const val MAX_CLICK_DISTANCE: Double = 4.5

    /**
     * 一次解析好的放置意图（预览与放置共用）。
     *
     * @param variant 真实变体（**不默认 ground**）
     * @param yaw 整体朝向（已按 `rotation: four` 量化）
     * @param element 该变体里要渲染的元素
     */
    data class Resolved(
        val worldName: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val entry: PreserveCatalog.Entry,
        val family: PreserveCatalog.Family,
        val variant: PreserveCatalog.Variant,
        val element: PreserveCatalog.Element,
        val yaw: Float,
    ) {
        /** 供日志/诊断的一行描述。 */
        fun describe(): String = "create:${entry.id} variant=${variant.name} yaw=$yaw ($x,$y,$z)"
    }

    // ---------------------------------------------------------------- 结果类型

    /** 放置结果。**只有 [Placed] 允许调用方扣物品**；其余分支世界零改动（或已完整回滚）。 */
    sealed interface PlaceResult {

        /** 放置成功。 */
        data class Placed(val cell: PacketFurnitureHost.Cell) : PlaceResult

        /** 该格已有家具/别的模块占用（**含本模块自己的**）：不覆盖、不扣物品。 */
        data class Occupied(val reason: String) : PlaceResult

        /** 目录里没有这件家具（配置未加载或不是保留家具家族）。 */
        data class NotRegistered(val reason: String) : PlaceResult

        /** 世界已改但纯包视觉发不出来：已按原方块快照回滚，调用方不得扣物品。 */
        data class VisualUnavailable(val reason: String) : PlaceResult

        /** 其它明确失败（CE 拒绝放方块等）：世界已回滚。 */
        data class Refused(val reason: String) : PlaceResult

        /** 当前线程不拥有该格区域（Folia）：世界一个字节都没改。 */
        data object WrongThread : PlaceResult
    }

    /** 拆除结果。 */
    sealed interface BreakResult {

        data class Broken(val cell: PacketFurnitureHost.Cell, val dropped: Boolean) : BreakResult

        data class NotOurs(val reason: String) : BreakResult

        data class Failed(val reason: String) : BreakResult

        data object WrongThread : BreakResult
    }

    /** 点击结果。 */
    sealed interface ClickResult {

        data class Carrier(val cell: PacketFurnitureHost.Cell) : ClickResult

        /**
         * 命中的是**零碰撞装饰**（桌布 / 窗户 / 栅栏）。
         *
         * 名字沿用最初的 `TableCloth`：本批次新增窗户与栅栏后，它代表的是"零碰撞类"
         * 而不是只有桌布。**刻意不改名也不新增子类型** —— A12 的监听器里已有
         * `is ClickResult.TableCloth ->` 分支，改名/加分支会打断那处接线；
         * 语义由本条注释与 [PreserveCarrier.rayClick] 的文档承担。
         */
        data class TableCloth(val cell: PacketFurnitureHost.Cell) : ClickResult

        data object NotOurs : ClickResult
    }

    // ---------------------------------------------------------------- 解析

    /**
     * **唯一的落点/形态解析入口**（预览与放置共用）。
     *
     * 落点按原版放置语义：视线命中的方块若可替换就用它自己，否则用**命中面相邻格**
     * （右键点桌面顶面 → 桌上那一格）。命中面为 SELF 或没打到方块 → `null`。
     *
     * 变体取该家具的**唯一变体**（本轮 67 件都是 `ground`）；多变体时返回 `null`，
     * 不替调用方猜 —— 猜错会把吊顶家具摆在桌上。
     *
     * @param yawOverride 调用方已算好的朝向；`null` = 按玩家朝向量化（`rotation: four`）
     */
    fun resolve(player: Player, heldCeId: String, yawOverride: Float? = null): Resolved? {
        val bare = heldCeId.substringAfter(':')
        val entry = PreserveCatalog.current.entry(bare) ?: return null
        val family = PreserveCatalog.familyOf(bare) ?: return null
        val variant = entry.soleVariant() ?: return null
        val element = variant.elements.firstOrNull { it.type == "item_display" } ?: return null
        val target = targetCellOf(player) ?: return null
        val yaw = yawOverride ?: PreserveGeometry.quantizeYaw(player.location.yaw)
        return Resolved(
            worldName = player.world.name,
            x = target.first, y = target.second, z = target.third,
            entry = entry,
            family = family,
            variant = variant,
            element = element,
            yaw = yaw,
        )
    }

    // ---------------------------------------------------------------- 放置

    /**
     * 从预览放置一件保留家具。
     *
     * **内部就是 `resolve` + `placeResolved`**，与预览链同源（不另算一次射线）。
     * 调用方若已经用 [resolve] 拿到结果做预览，请直接调 [placeResolved]，避免两次解析出现分歧。
     */
    fun placeFromPreview(player: Player, world: World, heldCeId: String, now: Long): PlaceResult {
        if (world.name != player.world.name) {
            return PlaceResult.Refused("玩家所在世界与目标世界不同，拒绝放置")
        }
        val resolved = resolve(player, heldCeId)
            ?: return PlaceResult.NotRegistered(
                "无法解析 create:${heldCeId.substringAfter(':')} 的放置意图" +
                    "（不是保留家具 / 配置未加载 / 多变体 / 没有目标格）",
            )
        return placeResolved(world, resolved, now)
    }

    /**
     * 按**已解析**的意图放置（预览链与命令链的唯一收尾入口）。
     *
     * 家族、变体、朝向、元素全部取自 [resolved]，不再二次推导。
     */
    fun placeResolved(world: World, resolved: Resolved, now: Long = System.currentTimeMillis()): PlaceResult {
        val logger = MuCreatePlugin.plugin.logger
        val entry = resolved.entry
        val family = resolved.family
        val x = resolved.x
        val y = resolved.y
        val z = resolved.z
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            logger.warning("[preserve] 在 $where 放置 ${entry.id} 失败：不在该格所属区域线程")
            return PlaceResult.WrongThread
        }
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)

        // 1) 归属：该格已有**任何**记录就不碰（含本模块自己的 —— 覆盖会丢上一件并重复扣物品）
        val existingBefore = PacketFurnitureHost.lookup(cell)
        if (existingBefore != null) {
            return PlaceResult.Occupied("格位已由 ${existingBefore.ownerTag} 登记（owner=${existingBefore.ownerTag}）")
        }
        // 2) 占位：不覆盖任何非可替换方块（桌布同样要先占住空格）
        val block = world.getBlockAt(x, y, z)
        if (!runCatching { block.isReplaceable }.getOrDefault(false)) {
            return PlaceResult.Occupied("该格被 ${block.type} 占用")
        }
        // 3) 载体方块：只有非零碰撞家族才有。已有同 id 载体也算已占用（幂等修复不走这里）
        val carrierId = PreserveCatalog.carrierBlockId(entry.id)
        if (carrierId != null && probeCarrierId(block) == carrierId) {
            return PlaceResult.Occupied("该格已经是载体方块 $carrierId")
        }

        // 4) 原方块快照（连状态一起），回滚用它而不是一律写空气
        val snapshot = runCatching { block.blockData }.getOrNull()
        var placedCarrier = false
        if (carrierId != null) {
            if (runCatching { CraftEngineBlocks.byId(Key.of(PreserveCatalog.NS, entry.id.substringAfter(':'))) }.getOrNull() == null) {
                return PlaceResult.NotRegistered("CE 未注册载体方块 $carrierId（blocks/carriers.yml 缺失该条目）")
            }
            val ok = runCatching {
                CraftEngineBlocks.place(Location(world, x.toDouble(), y.toDouble(), z.toDouble()), Key.of(PreserveCatalog.NS, entry.id.substringAfter(':')), false)
            }.getOrDefault(false)
            if (!ok) return PlaceResult.Refused("CraftEngineBlocks.place 拒绝放置 $carrierId")
            placedCarrier = true
            // 回读：CraftEngineBlocks.place 的返回值不足以为证，必须看世界事实
            val actual = probeCarrierId(world.getBlockAt(x, y, z))
            if (actual != carrierId) {
                restoreOriginal(world, x, y, z, snapshot)
                return PlaceResult.Refused("放置后回读该格是 $actual，不是 $carrierId（已恢复原方块）")
            }
        }

        // 5) 视觉 + 归属记录；失败按快照回滚，且**只清本次新建的记录**
        val target = PreserveDisplay.Target(
            entry = entry,
            variant = resolved.variant,
            yaw = resolved.yaw,
            element = resolved.element,
            family = family,
        )
        if (!PreserveDisplay.publish(world, x, y, z, target, PreserveDisplay.Mode.NEW)) {
            if (placedCarrier && carrierId != null) restoreOriginal(world, x, y, z, snapshot)
            return PlaceResult.VisualUnavailable(
                "纯包视觉发布失败（后端不可用或物品取不到）；已恢复原方块，不扣物品",
            )
        }
        logger.info(
            "[preserve] $where 放置 ${resolved.describe()}（${family.suffix}，" +
                (carrierId?.let { "载体方块 $it" } ?: "零碰撞·无方块") + "）@$now",
        )
        return PlaceResult.Placed(cell)
    }

    /**
     * 恢复放置前的原方块。
     *
     * 用放置前的 [BlockData] 快照，而不是 `setType(AIR)`：目标格原本可能是水、含水方块、
     * 草径这类"可替换但有内容"的状态，一律写空气等于替玩家删东西。
     * 快照取不到（极端情况下读失败）才退回空气，并明确告警。
     */
    private fun restoreOriginal(world: World, x: Int, y: Int, z: Int, snapshot: BlockData?): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val block = world.getBlockAt(x, y, z)
        val carrierId = probeCarrierId(block)
        if (carrierId != null) {
            runCatching { CraftEngineBlocks.remove(block) }
        }
        val stillCarrier = probeCarrierId(world.getBlockAt(x, y, z))
        if (stillCarrier != null) {
            logger.warning(
                "[preserve] ${world.name}($x,$y,$z) 回滚载方块失败：该格仍是 create:$stillCarrier，需人工核对",
            )
            return false
        }
        val restore = snapshot
        if (restore == null) {
            logger.warning(
                "[preserve] ${world.name}($x,$y,$z) 没有原方块快照，回滚后退回空气；该格若原本是水/含水方块需人工核对",
            )
            runCatching { world.getBlockAt(x, y, z).type = org.bukkit.Material.AIR }
            return true
        }
        runCatching { world.getBlockAt(x, y, z).blockData = restore }
        return true
    }

    // ---------------------------------------------------------------- 拆除

    /**
     * 拆一格保留家具。
     *
     * @param drop 是否掉落身份物品（**只在这里掉一次**；调用方不得再掉第二份）
     */
    fun breakAt(world: World, x: Int, y: Int, z: Int, drop: Boolean = true): BreakResult {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) return BreakResult.WrongThread

        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val record = PacketFurnitureHost.lookup(cell)
            ?: return BreakResult.NotOurs("该格没有本插件的登记记录")
        if (record.ownerTag != OWNER_TAG) return BreakResult.NotOurs("该格由 ${record.ownerTag} 登记，拒绝拆除")
        // 旧根仍归 CE 的记录（adoptLegacy 留下的 CRAFTENGINE）不是纯包家具，不能按纯包拆
        if (record.visualSource == PacketFurnitureHost.VisualSource.CRAFTENGINE) {
            return BreakResult.NotOurs("该格是 CE 发包的旧根记录，不走纯包拆除")
        }

        val id = record.furnitureId
        val family = PreserveCatalog.familyOf(id)

        // 1) 有载体方块：回读确认「移除前是我方载体」「移除后确实不是了」
        val carrierId = PreserveCatalog.carrierBlockId(id)
        if (carrierId != null) {
            val before = probeCarrierId(world.getBlockAt(x, y, z))
            if (before != carrierId) {
                PreserveDisplay.retract(world, x, y, z)
                logger.warning("[preserve] $where 的 $id 记录已过期：该格实际是 ${before ?: "非我方载体"}，已清记录与视觉，不掉物品")
                return BreakResult.Failed("该格已不是 $carrierId（记录过期已清理，未掉落物品）")
            }
            runCatching { CraftEngineBlocks.remove(world.getBlockAt(x, y, z)) }
            val after = probeCarrierId(world.getBlockAt(x, y, z))
            if (after != null) {
                logger.warning("[preserve] $where 拆除 $carrierId 未生效：回读该格仍是 create:$after（返回值不可信）")
                return BreakResult.Failed("回读该格仍是 create:$after，移除未生效")
            }
        }

        // 2) 零碰撞装饰（桌布/窗/栅栏）：世界里没有方块可拆，只确认那一格没被别人占掉。
        //
        //    ## 为什么这里的 `isReplaceable` 判据是成立的（回答 A12 的疑问）
        //
        //    不变量：**零碰撞装饰的 Host 记录格 = 它自己占的那一格，且放置时该格必为空气。**
        //    依据有三条，都可复核：
        //    1. 这 36 件的物品规则都是 `rules: {ground: {rotation: four, alignment: center}}`
        //       —— `ground` + `center` 表示"站在自己那一格的中心"，不做贴面偏移；
        //    2. 命中框是 `interaction position 0,0,0 / width 1 / height 1`，即**本格**整格；
        //    3. [placeResolved] 在放置前要求 `block.isReplaceable`，所以记录建立时该格一定是空气。
        //
        //    因此"该格不再是可替换方块"只可能意味着**玩家后来在这格放了东西**
        //    （记录确实过期，装饰已经不存在了），此时摘视觉并**不掉物品**是正确的，
        //    不是"贴面装饰被墙占住导致拆不掉"。
        //
        //    如果将来要支持"贴面格 = 已有方块"的装饰，必须同时改放置语义（允许非可替换格）
        //    并把这里的过期判据换成别的证据；**不要只改这一处**，否则会出现
        //    "拆掉玩家墙上的方块来拆装饰"这类破坏性行为。
        if (carrierId == null) {
            val block = world.getBlockAt(x, y, z)
            if (!runCatching { block.isReplaceable }.getOrDefault(false)) {
                PreserveDisplay.retract(world, x, y, z)
                logger.warning("[preserve] $where 的 $id 记录已过期：该格已被 ${block.type} 占用，已清记录与视觉，不掉物品")
                return BreakResult.Failed("该格已被 ${block.type} 占用（记录过期已清理，未掉落物品）")
            }
        }

        PreserveDisplay.retract(world, x, y, z)

        var dropped = false
        if (drop) dropped = dropIdentity(world, x, y, z, record, family)
        logger.info("[preserve] $where 拆除 $id（${family?.suffix ?: "未知家族"}）")
        return BreakResult.Broken(cell, dropped)
    }

    /**
     * 掉落**身份物品**（`create:<id>`），一次。
     *
     * 不按方块类型掉（载体是透明树叶，掉原版树叶等于白送方块且家具再也拼不回来）。
     */
    private fun dropIdentity(
        world: World,
        x: Int, y: Int, z: Int,
        record: PacketFurnitureHost.Record,
        family: PreserveCatalog.Family?,
    ): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val entry = PreserveCatalog.current.entry(record.furnitureId)
        val id = entry?.settingsItem ?: record.furnitureId
        val item: ItemStack? = runCatching {
            CraftEngineItems.byId(Key.of(PreserveCatalog.NS, id.substringAfter(':')))?.buildBukkitItem()
        }.getOrNull()
        if (item == null || item.type.isAir) {
            logger.warning(
                "[preserve] ${world.name}($x,$y,$z) 拆除 ${record.furnitureId} 后取不到物品 create:${id.substringAfter(':')}" +
                    "（${family?.suffix ?: "未知家族"}），该件没有掉落",
            )
            return false
        }
        runCatching { world.dropItemNaturally(Location(world, x + 0.5, y + 0.5, z + 0.5), item) }
        return true
    }

    // ---------------------------------------------------------------- 点击

    /**
     * 点到某个方块时的归属判定（有载体方块的那 48 件走这里）。
     */
    fun clickAt(world: World, block: Block): ClickResult {
        val id = probeCarrierId(block) ?: return ClickResult.NotOurs
        val bare = id.substringAfter(':')
        val family = PreserveCatalog.familyOf(bare) ?: return ClickResult.NotOurs
        if (family.zeroCollision) return ClickResult.NotOurs
        return ClickResult.Carrier(PacketFurnitureHost.Cell.of(world, block.x, block.y, block.z))
    }

    /**
     * 该格是否登记着一件**零碰撞装饰**（桌布 / 窗户 / 栅栏）。
     *
     * 名字沿用 `tableclothAt`：语义已经是"零碰撞类"，可直接作为既有 `AimTrace` 的
     * `isFurniture` 谓词使用。**未改名**以免打断 A12 的既有调用。
     */
    fun tableclothAt(world: World, x: Int, y: Int, z: Int): Boolean {
        val record = PacketFurnitureHost.lookup(world, x, y, z) ?: return false
        if (record.ownerTag != OWNER_TAG) return false
        return PreserveCatalog.familyOf(record.furnitureId)?.zeroCollision == true
    }

    /**
     * 射线点击：在玩家视线方向上找**已登记的零碰撞装饰**（桌布 / 窗户 / 栅栏）。
     *
     * 它们没有方块也没有实体，Bukkit 不会产生点击事件，只能按持久位置 + 射线自算。
     * 三条硬约束（缺一条就会"隔空点到家具"）：
     *
     * 1. **只认本模块记录**（`ownerTag == preserve` 且 `visualSource == PLUGIN_PACKET`）；
     * 2. **遮挡**：射线到该格的距离必须不在任何实体方块命中点之后 —— 隔着墙不能点；
     * 3. **距离**：不超过 [maxDistance]。
     *
     * 只遍历已登记记录、且只查玩家附近区块，不做世界方块扫描。
     */
    fun rayClick(player: Player, maxDistance: Double = MAX_CLICK_DISTANCE): ClickResult {
        val eye = player.eyeLocation
        val world = eye.world ?: return ClickResult.NotOurs
        val direction = eye.direction
        if (direction.lengthSquared() < 1.0e-9) return ClickResult.NotOurs

        // 遮挡基准：先看视线上的实体方块命中点（不含流体，避免自己站在水里就点不到）
        val blockHit = runCatching {
            world.rayTraceBlocks(eye, direction, maxDistance, FluidCollisionMode.NEVER, true)
        }.getOrNull()
        val blockDistance = blockHit?.hitPosition?.distance(eye.toVector()) ?: Double.MAX_VALUE

        var best: PacketFurnitureHost.Cell? = null
        var bestDistance = Double.MAX_VALUE
        val maxChunkRadius = (maxDistance / 16.0).toInt() + 1
        val eyeChunkX = eye.blockX shr 4
        val eyeChunkZ = eye.blockZ shr 4

        for (record in PacketFurnitureHost.records()) {
            if (record.ownerTag != OWNER_TAG) continue
            if (record.visualSource != PacketFurnitureHost.VisualSource.PLUGIN_PACKET) continue
            if (record.cell.worldId != world.uid) continue
            if (kotlin.math.abs(record.cell.chunkX - eyeChunkX) > maxChunkRadius) continue
            if (kotlin.math.abs(record.cell.chunkZ - eyeChunkZ) > maxChunkRadius) continue
            val family = PreserveCatalog.familyOf(record.furnitureId) ?: continue
            if (!family.zeroCollision) continue
            val entry = PreserveCatalog.current.entry(record.furnitureId) ?: continue
            val variant = record.variant?.let { entry.variant(it) } ?: entry.soleVariant() ?: continue
            val box = PreserveGeometry.clickBoxOf(variant) ?: continue
            val distance = PreserveGeometry.rayHitsCell(
                originX = eye.x, originY = eye.y, originZ = eye.z,
                dirX = direction.x, dirY = direction.y, dirZ = direction.z,
                cellX = record.cell.x, cellY = record.cell.y, cellZ = record.cell.z,
                box = box,
                maxDistance = maxDistance,
            ) ?: continue
            // 遮挡：桌布必须在实体方块命中点之前（留 1e-3 容差，避免贴面误判）
            if (distance > blockDistance + 1.0e-3) continue
            if (distance < bestDistance) {
                bestDistance = distance
                best = record.cell
            }
        }
        val cell = best ?: return ClickResult.NotOurs
        return ClickResult.TableCloth(cell)
    }

    // ---------------------------------------------------------------- CE 方块探测

    /**
     * 该格的 CE 自定义方块 id（`create:xxx`）；不是 CE 方块返回 `null`。
     *
     * **只认 CE 自己的记录**：世界里一块恰好长得像的原版方块不算数。
     */
    fun probeCarrierId(block: Block): String? {
        if (!runCatching { CraftEngineBlocks.isCustomBlock(block) }.getOrDefault(false)) return null
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(block) }.getOrNull() ?: return null
        val id = runCatching { state.owner().value().id() }.getOrNull() ?: return null
        return "${id.namespace()}:${id.value()}"
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 玩家要放置的目标格：按原版放置语义。
     *
     * 命中方块可替换 → 用它自己；否则用**命中面相邻格**（右键点桌面顶面 → 桌上那格）。
     * 这一条不是细节：直接用命中方块会让"往桌上铺桌布"永远 [PlaceResult.Occupied]。
     */
    private fun targetCellOf(player: Player): Triple<Int, Int, Int>? {
        val hit = runCatching { player.rayTraceBlocks(MAX_CLICK_DISTANCE) }.getOrNull() ?: return null
        val block = hit.hitBlock ?: return null
        val target = if (runCatching { block.isReplaceable }.getOrDefault(false)) {
            block
        } else {
            val face = hit.hitBlockFace ?: return null
            if (face.modX == 0 && face.modY == 0 && face.modZ == 0) return null
            block.getRelative(face)
        }
        return Triple(target.x, target.y, target.z)
    }
}
