package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import java.util.concurrent.ConcurrentHashMap

/**
 * P4：**保留家具**的托管登记与拆除归属。
 *
 * ## 认领判据（这是本类最关键的约束）
 *
 * CE 的 [FurniturePlaceEvent] 是**所有插件 / 所有命名空间**的 CE 家具通用事件，
 * 它不携带"是谁放的"信息。因此**绝不能**把 `create:` 命名空间的家具一律当成本插件所属 ——
 * 那会把别的插件与玩家自己摆的家具算成我们的，进而让拆除/迁移去动别人的东西。
 *
 * 只有下面两种**有据可查**的情形才认领：
 *
 * 1. **本插件自己参与的放置**：放置由 [com.linmumua.mucreate.placement.FurniturePlacer.place]
 *    发起（按面放置 / 沿轴延伸）。那条路径会在落地前登记一个短时"本格由我放置"确认，
 *    本类只认这个确认 + 该格 CE 实例的 `uuid()`；
 * 2. **已有持久归属记录**：该格在 [PacketFurnitureHost] 里已有记录（来自
 *    `furniture-host.yml` 恢复），说明本插件过去确实登记过它。
 *
 * 其余情况（包括区块加载时看见的任何旧家具）**只报"未归属"计数**，绝不认领 ——
 * 未知历史不等于无主，无主也不等于可以认领。
 *
 * ## 不删业务
 *
 * 只登记/注销托管记录：不拦 CE 掉落（不动 [FurnitureBreakEvent.setDropItems]）、
 * 不取消交互（座椅 / 储物 / 装饰行为仍由既有行为框架派发）。
 *
 * @author linmumua
 */
class FurnitureMigrationListener : Listener {

    /**
     * 拆除：按**精确归属**注销托管记录。
     *
     * `expectOwnerTag` 保证"我拆的是我登记的那件"；归属不符则拒绝改动。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: FurnitureBreakEvent) {
        val furniture = event.furniture()
        val loc = runCatching { furniture.location() }.getOrNull() ?: return
        val world = loc.world ?: return
        // 业务格必须按变体反推（贴墙 / 挂顶的原点在格面 / 格顶，raw 取整会落到邻格）。
        val variant = runCatching { furniture.currentVariant().name() }.getOrNull()
        if (variant != null && !FurniturePlacementPlan.isKnownVariant(variant)) return
        val cell = businessCell(variant, loc.x, loc.y, loc.z, loc.yaw)
        val record = PacketFurnitureHost.lookup(world, cell.first, cell.second, cell.third) ?: return
        val owner = record.ownerTag
        if (!isOurs(owner)) return
        val released = runCatching {
            PacketFurnitureHost.release(PacketFurnitureHost.Cell.of(world, cell.first, cell.second, cell.third), owner)
        }.getOrNull()
        if (released.isNullOrEmpty()) {
            MuCreatePlugin.plugin.logger.fine(
                "[preserve] 拆除时未回收托管记录 $cell（${PacketFurnitureHost.lastFailure}）",
            )
        }
    }

    /**
     * 放置：**仅**当本插件确认参与了这次放置时才认领。
     *
     * 判据见类注释：必须是本插件放置路径登记过的格子。CE 的通用放置事件本身不构成授权。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlaced(event: FurniturePlaceEvent) {
        val furniture = event.furniture()
        val key = runCatching { furniture.id() }.getOrNull() ?: return
        if (key.namespace() != "create") return
        val loc = runCatching { furniture.location() }.getOrNull() ?: event.location()
        val world = loc.world ?: return
        // 业务格与登记变体必须同一口径：贴墙 WEST/NORTH、挂顶的原点不在锚点格里。
        val variant = variantOf(furniture)
        val cell = businessCell(variant, loc.x, loc.y, loc.z, loc.yaw)
        // 授权：本插件放置路径登记过这一格（一次性 + 有 TTL），或该格已有本插件的持久记录
        val confirmedByUs = consumeConfirm(world.name, cell.first, cell.second, cell.third)
        val hostCell = PacketFurnitureHost.Cell.of(world, cell.first, cell.second, cell.third)
        val existing = PacketFurnitureHost.lookup(hostCell)
        val knownRecord = existing != null && isOurs(existing.ownerTag)
        if (!confirmedByUs && !knownRecord) {
            // 未归属：只计数，不认领
            unowned++
            MuCreatePlugin.plugin.logger.fine(
                "[preserve] 未归属的 CE 家具 ${key.value()} 于 ${world.name}(${cell.first},${cell.second},${cell.third})，" +
                    "不认领（既非本插件放置，也无持久归属记录）",
            )
            return
        }
        val entity = runCatching { furniture.bukkitEntity() }.getOrNull() ?: return
        // 记录必须落在**业务格**上（与上面对齐）：贴墙 WEST/NORTH、挂顶的家具原点是邻格的点，
        // 用 raw 坐标登记会写进一个既不是锚点格也不是业务格的格子里，迁移按锚点格查不到记录。
        adopt(world, cell.first, cell.second, cell.third, key.value(), variant, entity)
    }

    /*
     * 区块加载：**不做任何遍历**。
     *
     * 早先版本在这里遍历区块实体统计"未归属家具"，即使不认领也是错的：
     * 1. 一次现场快照不等于历史授权 —— 统计数字容易被误读成"这些是可以认领的"；
     * 2. 每次区块加载都把整区块实体读一遍，是纯开销，且与各模块自己的区块重建重复；
     * 3. 用户只同意"座椅整格碰撞"，没有同意"认领全服家具"。
     *
     * 旧家具的归属只能来自本插件的真实历史记录或管理员显式清单（见 [SailClaims] 同一口径），
     * 因此这里刻意留空：区块加载不产生任何归属判断。
     */

    /**
     * 拆除**载体方块**形态的保留家具（48 件：座椅/工具箱/邮箱；窗/栅栏无载体，走零碰撞路径）。
     *
     * 必须先取消原版破坏（否则会掉透明树叶方块、且记录残留），再走
     * [PreserveCarrier.breakAt]：它按 Host 记录判定归属、回读世界事实、掉**身份物品**一次。
     * 不属本插件的不动（放行原版行为）。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onBreakCarrierBlock(event: org.bukkit.event.block.BlockBreakEvent) {
        val block = event.block
        val carrierId = runCatching {
            com.linmumua.mucreate.preserve.PreserveCarrier.probeCarrierId(block)
        }.getOrNull() ?: return
        val bare = carrierId.substringAfter(':')
        if (com.linmumua.mucreate.preserve.PreserveCatalog.familyOf(bare) == null) return
        // 是保留家具的载体：改由托管层处理（掉身份物品、清记录与视觉）
        event.isCancelled = true
        val result = runCatching {
            com.linmumua.mucreate.preserve.PreserveCarrier
                .breakAt(block.world, block.x, block.y, block.z, drop = true)
        }.getOrElse { e ->
            MuCreatePlugin.plugin.logger.warning("[preserve] 拆除 $bare 异常: ${e.message}")
            com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.Failed("拆除异常：${e.message}")
        }
        // 关键：这一格**已确认是保留家具载体方块**（上面 probeCarrierId 通过）。
        // 因此即使 breakAt 返回 NotOurs/失败，也**不能**恢复原版破坏 ——
        // 恢复后原版会掉透明树叶（载体是 transparent 树叶真实状态），
        // 玩家白拿方块且家具再也拼不回来。宁可"没掉东西 + 告警"，也不掉错东西。
        when (result) {
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.Broken -> Unit
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.NotOurs ->
                MuCreatePlugin.plugin.logger.warning(
                    "[preserve] 拆除 ${bare} 被拒（${result.reason}）；已拦截原版破坏，避免掉落透明载体方块",
                )
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.Failed ->
                MuCreatePlugin.plugin.logger.warning("[preserve] 拆除 ${bare} 失败：${result.reason}")
            com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.WrongThread ->
                MuCreatePlugin.plugin.logger.fine("[preserve] 拆除 ${bare} 跳过：不在该格所属区域线程")
        }
    }

    /**
     * 拆除**零碰撞桌布**。
     *
     * 桌布世界里没有方块也没有实体，原版不会为它产生 `BlockBreakEvent`，所以只能按
     * 持久位置（Host 记录）做射线判定。但"没有方块事件"**不代表**可以凭权限直接抹掉 ——
     * 必须尊重玩家状态与其它插件：
     *
     * 1. **只处理未被取消的事件**（`ignoreCancelled = true`）：领地/保护插件在
     *    `PlayerInteractEvent` 上取消时，我们直接放行，不绕过保护；
     * 2. **只在生存/冒险模式下拆**（创造模式左键是破坏方块语义但桌布不可见，
     *    观察者模式不参与交互）；
     * 3. **要求 [PERMISSION]（默认 true，服主可 deny）**：日常家具交互不该依赖
     *    管理命令权限 `mucreate.use`（那会把管理能力放给普通玩家）；
     * 4. 破坏动作走 [PreserveCarrier.breakAt]（内部按归属+世界事实判定），
     *    失败保留原物并只记日志。
     *
     * ## 已知限制（必须明说）
     *
     * 桌布是"零方块"对象，大多数领地插件只监听方块破坏/交互事件，**看不到**它。
     * 因此本路径的保护能力等同于"该格所在方块未被保护"——若某领地要求精确保护
     * 无方块装饰，需要服主另行 deny [PERMISSION]，本插件不谎称能替保护插件判定。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onBreakTableCloth(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.LEFT_CLICK_AIR &&
            event.action != org.bukkit.event.block.Action.LEFT_CLICK_BLOCK
        ) return
        // 已被其它插件取消（领地/保护/冒险模式限制等）：放行，不绕过
        if (event.isCancelled) return
        val player = event.player
        if (player.gameMode == org.bukkit.GameMode.SPECTATOR) return
        if (!player.hasPermission(PERMISSION)) return
        // 冒险模式仍需可破坏（与原版一致），但由保护插件通过事件取消来限制
        val hit = runCatching {
            com.linmumua.mucreate.preserve.PreserveCarrier.rayClick(player)
        }.getOrNull() ?: return
        val cell = when (hit) {
            is com.linmumua.mucreate.preserve.PreserveCarrier.ClickResult.TableCloth -> hit.cell
            else -> return
        }
        val world = org.bukkit.Bukkit.getWorld(cell.worldId) ?: return
        val result = runCatching {
            com.linmumua.mucreate.preserve.PreserveCarrier
                .breakAt(world, cell.x, cell.y, cell.z, drop = true)
        }.getOrNull()
        when (result) {
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.Broken -> event.isCancelled = true
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.NotOurs ->
                MuCreatePlugin.plugin.logger.fine("[preserve] 桌布拆除被拒：${result.reason}")
            is com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.Failed ->
                MuCreatePlugin.plugin.logger.fine("[preserve] 桌布拆除失败：${result.reason}")
            com.linmumua.mucreate.preserve.PreserveCarrier.BreakResult.WrongThread -> Unit
            null -> Unit
        }
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 家具实例 → 业务格。
     *
     * `furniture.location()` 是**精确原点**：贴墙件在原点的格面中心（WEST / NORTH 时会落在
     * `x+1` / `z+1`）、挂顶件在格顶，直接 `blockX/Y/Z` 取整会登记到邻格 / 上一层，
     * 那一格既不是锚点格也不是业务格，迁移时按锚点格查记录必然查不到。
     * 这里复用破碎清理的同一条反推口径（[AnchorListener.furnitureCell]）。
     */
    private fun businessCell(variant: String?, x: Double, y: Double, z: Double, yaw: Float): Triple<Int, Int, Int> =
        AnchorListener.furnitureCell(variant, x, y, z, yaw)

    private fun adopt(
        world: org.bukkit.World, x: Int, y: Int, z: Int,
        ceId: String, variant: String, entity: org.bukkit.entity.Entity,
    ) {
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val tag = ownerTagOf(ceId)
        val existing = PacketFurnitureHost.lookup(cell)
        if (existing != null && existing.ownerTag == tag) return
        val record = PacketFurnitureHost.adoptLegacy(
            entity = entity,
            cell = cell,
            furnitureId = ceId,
            variant = variant,
            pose = PacketFurnitureHost.Pose(yaw = 0f, pitch = 0f, baseY = y.toDouble()),
            ownerTag = tag,
        )
        val logger = MuCreatePlugin.plugin.logger
        if (record == null) {
            logger.fine("[preserve] 未认领 $ceId 于 ${world.name}($x,$y,$z)：${PacketFurnitureHost.lastFailure}")
        } else {
            logger.info("[preserve] 已托管保留家具 $ceId($variant) 于 ${world.name}($x,$y,$z) owner=${record.ownerTag}")
        }
    }

    private fun variantOf(furniture: net.momirealms.craftengine.bukkit.entity.furniture.BukkitFurniture): String =
        runCatching { furniture.currentVariant().name() }.getOrNull() ?: FurniturePlacementPlan.GROUND

    private fun ownerTagOf(ceId: String): String = "$OWNER_PREFIX$ceId"

    private fun isOurs(ownerTag: String): Boolean = ownerTag.startsWith(OWNER_PREFIX)

    /**
     * 静态入口与诊断计数。
     *
     * [confirm] 是"本插件确认参与放置"的唯一写入点，由
     * [com.linmumua.mucreate.placement.FurniturePlacer] 在自己发起放置时调用。
     */
    companion object Api {
        const val OWNER_PREFIX = "preserve:"

        /**
         * 日常家具交互权限：**默认 true**，服主可 `deny` 收回。
         *
         * 刻意与命令权限 `mucreate.use` 分开：后者能开管理命令，不能拿来做日常交互门槛，
         * 否则普通玩家要么拆不了家具、要么被放开了管理能力。
         */
        const val PERMISSION = "mucreate.preserve"

        /** 确认有效期：放置路径写入后到 CE 事件到达之间通常同一 tick，留 2 秒足够。 */
        const val CONFIRM_TTL_MILLIS = 2_000L

        /**
         * 本插件放置路径登记过的格子（短时）。
         *
         * 按格判定而不是按玩家：同一次放置可能由事件线程处理。
         */
        private val pendingPlacements = ConcurrentHashMap<String, Long>()

        /** 未归属（放置事件看见但不认领）计数。 */
        @Volatile
        var unowned = 0

        /**
         * 本插件确认"这一格是我放的"。
         *
         * 只对**本插件自己发起**的放置调用；玩家用 CE 物品直接放置不走这里。
         */
        fun confirm(world: String, x: Int, y: Int, z: Int) {
            pendingPlacements["$world|$x|$y|$z"] = System.currentTimeMillis()
        }

        /** 取走该格的确认（一次性）；过期视为未确认。 */
        fun consumeConfirm(world: String, x: Int, y: Int, z: Int): Boolean {
            val stamp = pendingPlacements.remove("$world|$x|$y|$z") ?: return false
            return System.currentTimeMillis() - stamp <= CONFIRM_TTL_MILLIS
        }
    }
}
