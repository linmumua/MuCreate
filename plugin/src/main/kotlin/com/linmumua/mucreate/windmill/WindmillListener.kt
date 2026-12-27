package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.Block
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent

/**
 * 风车结构收集的**事件入口**：把"世界变了"翻译成 [WindmillFeature] 的一次重扫。
 *
 * ## 为什么单独一个监听器
 *
 * 传动件的事件入口（[com.linmumua.mucreate.listener.CustomBlockListener]）与家具入口
 * （[com.linmumua.mucreate.listener.FurniturePlaceListener]）都只管"登记 / 摆放校验"，
 * 风车是**派生数据**（帆数），不该塞进它们的流程里。这里只旁听事件，
 * 不改任何既有分支，也不取消任何事件。
 *
 * ## 线程
 *
 * CE 与 Bukkit 的这些事件都在**方块 / 家具所在区域线程**上派发，
 * 而 [WindmillFeature] 的方法本身任意线程可调（它只派发、不读世界），
 * 所以这里不需要额外的线程处理。
 *
 * ## 只关心两类方块
 *
 * - 轴承（`windmill_bearing`，CE **方块**）：放置 / 破坏；
 * - 帆（`sail_frame` / 16 色 `<color>_sail`，CE **家具**）+ 羊毛（原版方块）。
 *
 * @author linmumua
 */
class WindmillListener : Listener {

    // ------------------------------------------------------------------ 轴承（CE 方块）

    /**
     * 轴承放下。
     *
     * **延后 1 tick** 再扫：本监听与 `CustomBlockListener.onPlaced`（负责登记锚点）
     * 都在 MONITOR，谁先注册谁先跑，而 [WindmillFeature] 需要从锚点表读轴向。
     * 延后一 tick 保证锚点已经写好，否则首扫会因为"没有轴向"直接跳过，
     * 玩家要等一个周期复核（5 秒）才看到转速。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCustomBlockPlace(event: CustomBlockPlaceEvent) {
        val id = createId(event.customBlock().id().asString()) ?: return
        if (id != BEARING) return
        val loc = event.location()
        val world = loc.world ?: return
        RegionDispatcher.runLaterAt(
            MuCreatePlugin.plugin,
            Location(world, loc.blockX + 0.5, loc.blockY + 0.5, loc.blockZ + 0.5),
            1L,
        ) { WindmillFeature.onBearingChanged(world.name, loc.blockX, loc.blockY, loc.blockZ, "轴承放置") }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCustomBlockBreak(event: CustomBlockBreakEvent) {
        val id = createId(event.customBlock().id().asString()) ?: return
        if (id != BEARING) return
        val loc = event.location()
        val world = loc.world ?: return
        WindmillFeature.onBearingBroken(world.name, loc.blockX, loc.blockY, loc.blockZ)
    }

    // ------------------------------------------------------------------ 帆（CE 方块六态载体）

    /**
     * 帆（含帆框）被**放置**：CE 方块事件。
     *
     * ## 为什么必须走 CE 事件，而不是原版 [BlockPlaceEvent]
     *
     * 上一版只监听原版方块事件，并用 `block.type.key` 去判 `isSailId`。这条在**新帆是
     * CE 方块载体**之后必然失效：载体的服务端材料是 `minecraft:iron_trapdoor`
     * （`blocks/carriers.yml` 把六态绑到活板门状态上），原版材料名永远不是
     * `white_sail` —— 于是"放下一片帆"完全不会被识别，风车不会重扫，
     * 玩家看到的是"加了帆但转速不变"，而且**没有任何报错**。
     *
     * 原版方块那一支因此收窄成**只处理羊毛**（`#minecraft:wool` 成员），见 [sailBlockChanged]。
     *
     * 注意：CE 的 `FurniturePlaceEvent` 仍保留（迁移期的旧家具帆还要认），
     * 两者不冲突：同一个位置不可能是方块载体又是家具。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSailBlockPlace(event: CustomBlockPlaceEvent) = sailBlockChanged(event.customBlock().id().asString(), event.location(), true)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSailBlockBreak(event: CustomBlockBreakEvent) = sailBlockChanged(event.customBlock().id().asString(), event.location(), false)

    /**
     * CE 方块 id → 帆变化。**只认 `create` 命名空间下的帆 / 帆框**。
     *
     * 载体换色（同格不同颜色）不会发放置/破坏事件，它走的是 A4 帆领域的显式放置链路
     * （`SailCarrier.place` 先占位再写状态）；在那条链路里同一格会先 `remove` 再 `place`，
     * 所以这里会收到一对 destroy/place 事件顺序，重扫是幂等的，不会把帆数算错。
     */
    private fun sailBlockChanged(rawId: String, loc: Location, added: Boolean) {
        val id = createId(rawId) ?: return
        if (!WindmillStructure.isSailId(id)) return
        val world = loc.world ?: return
        WindmillFeature.onSailChanged(
            world.name,
            WindmillStructure.Pos(loc.blockX, loc.blockY, loc.blockZ),
            added,
        )
    }

    // ------------------------------------------------------------------ 帆（迁移期旧 CE 家具）

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurniturePlace(event: FurniturePlaceEvent) {
        val f = event.furniture()
        val id = runCatching { f.id() }.getOrNull() ?: return
        if (id.namespace() != "create" || !WindmillStructure.isSailId(id.value())) return
        val loc = runCatching { f.location() }.getOrNull() ?: event.location()
        val world = loc.world ?: return
        val variant = runCatching { f.currentVariant().name() }.getOrNull() ?: FurniturePlacementPlan.GROUND
        val cell = FurniturePlacementPlan.placedFrom(variant, loc.x, loc.y, loc.z, loc.yaw)
        WindmillFeature.onSailChanged(
            world.name,
            WindmillStructure.Pos(cell.cellX, cell.cellY, cell.cellZ),
            added = true,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnitureBreak(event: FurnitureBreakEvent) {
        val f = event.furniture()
        val id = runCatching { f.id() }.getOrNull() ?: return
        if (id.namespace() != "create" || !WindmillStructure.isSailId(id.value())) return
        val loc = runCatching { f.location() }.getOrNull() ?: event.location()
        val world = loc.world ?: return
        val variant = runCatching { f.currentVariant().name() }.getOrNull() ?: FurniturePlacementPlan.GROUND
        val cell = FurniturePlacementPlan.placedFrom(variant, loc.x, loc.y, loc.z, loc.yaw)
        WindmillFeature.onSailChanged(
            world.name,
            WindmillStructure.Pos(cell.cellX, cell.cellY, cell.cellZ),
            added = false,
        )
    }

    // ------------------------------------------------------------------ 羊毛（原版方块也算帆）

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) = sailBlockChanged(event.block, added = true)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) = sailBlockChanged(event.block, added = false)

    /**
     * 原版方块形式的帆：**只有羊毛**（`#minecraft:wool` 成员）。
     *
     * 为什么不再用它判 CE 帆：新帆是 CE 方块，原版材料恒为 `iron_trapdoor`，
     * `isSailId` 永远不命中；反过来若把"活板门"当成帆，又会把玩家的普通活板门
     * 也当成帆去触发重扫。所以这里只保留真正的原版帆成员。
     *
     * 破坏时方块还没被移除，但这里只取坐标，不读状态，所以不影响。
     */
    private fun sailBlockChanged(block: Block, added: Boolean) {
        if (!isVanillaSailBlock(block)) return
        WindmillFeature.onSailChanged(
            block.world.name,
            WindmillStructure.Pos(block.x, block.y, block.z),
            added,
        )
    }

    /** 原版方块是否属于 `WINDMILL_SAILS`（当前只有羊毛是本插件的原版路径）。 */
    private fun isVanillaSailBlock(block: Block): Boolean {
        val id = block.type.key.key
        return WindmillStructure.isSailId(id) && !id.endsWith("_sail") && id != "sail_frame"
    }

    // ------------------------------------------------------------------ 区块

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        WindmillFeature.onChunkLoaded(event.world, event.chunk.x, event.chunk.z)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        WindmillFeature.onChunkUnloaded(event.world, event.chunk.x, event.chunk.z)
    }

    /** CE id 去命名空间；不是 `create` 命名空间返回 null。 */
    private fun createId(raw: String): String? {
        val ns = raw.substringBefore(':', "")
        val id = raw.substringAfter(':')
        return if (ns == "create") id else null
    }

    companion object {
        /** 风车轴承的 CE id（不含命名空间）。 */
        const val BEARING: String = "windmill_bearing"
    }
}
