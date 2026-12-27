package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.StaleCellHealer
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent

/**
 * 区块生命周期 → tracker 生命周期。
 *
 * 为什么必需：模型的 `DummyTracker` 没有实体锚点，
 * 区块卸载时 display 实体虽然会随区块消失，但 tracker 对象仍在 registry 里持有引用，
 * 区块重新加载后会出现「模型重复叠一份」或「tracker 指向已失效实体」。
 * 因此卸载即 close、加载即重建，且都在对应区块的区域线程上做。
 *
 * @author linmumua
 */
class AnchorListener : Listener {

    @EventHandler(ignoreCancelled = true)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        val world = event.world.name
        val cx = event.chunk.x
        val cz = event.chunk.z
        MuCreatePlugin.registry.removeChunk(world, cx, cz)
        com.linmumua.mucreate.placement.BlockPlacement.removeCasingsInChunk(world, cx, cz)
    }

    @EventHandler(ignoreCancelled = true)
    fun onChunkLoad(event: ChunkLoadEvent) {
        val world = event.world.name
        val cx = event.chunk.x
        val cz = event.chunk.z
        MuCreatePlugin.registry.respawnChunk(world, cx, cz)
        com.linmumua.mucreate.placement.BlockPlacement.respawnCasings(
            event.world,
            MuCreatePlugin.registry.snapshot().filter { it.world == world && it.chunkKey == (cx to cz) },
        )
    }

    /**
     * CE 家具被拆掉 → 移除锚点并重算传动网。
     *
     * 为什么必需：锚点不跟着方块走的话，拆掉一个齿轮后它仍留在传动网里，
     * 相邻齿轮会按「一个已经不存在的齿轮」继续算转速和方向，玩家看到的是
     * 「明明拆了还在传」。反过来，只删锚点不关 tracker 会留下幽灵展示实体。
     *
     * 用 CE 的 FurnitureBreakEvent 而不是 BlockBreakEvent：CE 家具是展示实体，
     * 不是真实方块，原版的方块破坏事件根本不会触发。
     */
    @EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnitureBreak(event: net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent) {
        val f = event.furniture()
        val key = runCatching { f.id() }.getOrNull() ?: return
        if (key.namespace() != "create") return
        val loc = runCatching { f.location() }.getOrNull() ?: event.location()
        val world = loc.world ?: return
        val variant = runCatching { f.currentVariant().name() }.getOrNull()
        // 变体名不在 ground / wall / ceiling 内时，placedFrom 会退回地面反推，原点可能算到别的格 → 删错格。
        // 这种无法可靠反推的情况不做清理（只记 fine 日志），交给其它清理链兜底。
        if (variant != null && !FurniturePlacementPlan.isKnownVariant(variant)) {
            MuCreatePlugin.plugin.logger.fine(
                "[break] 忽略变体 $variant 的 create 家具破碎于 ${world.name}(${loc.x},${loc.y},${loc.z})：" +
                    "变体名不是 ground/wall/ceiling，无法反推格子，不做反推清理",
            )
            return
        }
        val cell = furnitureCell(variant, loc.x, loc.y, loc.z, loc.yaw)
        // 必须走完整清理链：旧实现只 removeAt(原点取整)，
        // 1) 贴墙 / 挂顶家具的原点在相邻格的面上，取整落到别的格，锚点删错格；
        // 2) 从不清 loreProvider 的「坐标 → id」登记 —— isFurnitureCell / cellAt 永远判该格被占，
        //    于是原版方块照放、机械动力方块再也放不上去。
        // 但只清**本插件登记过**的格：既避免反推落空删错格，也避免误删第三方 create 家具
        // （第三方家具的格子不会被本插件的锚点 / lore 表登记，hasRecord 为 false）。
        if (!StaleCellHealer.hasRecord(world.name, cell.first, cell.second, cell.third)) {
            MuCreatePlugin.plugin.logger.fine(
                "[break] create 家具破碎于 ${world.name}(${cell.first},${cell.second},${cell.third}) " +
                    "不是本插件登记格，跳过清理（避免误删第三方家具 / 删错格）",
            )
            return
        }
        BlockPlacement.unregister(world.name, cell.first, cell.second, cell.third)
        com.linmumua.mucreate.valuebox.ValueBoxStore.remove(world.name, cell.first, cell.second, cell.third)
    }

    companion object {
        /** 家具实例 → 登记所在格（与 FurniturePlaceListener 登记时同一口径：变体 + 原点反推）。 */
        internal fun furnitureCell(variant: String?, x: Double, y: Double, z: Double, yaw: Float): Triple<Int, Int, Int> {
            val p = FurniturePlacementPlan.placedFrom(variant ?: FurniturePlacementPlan.GROUND, x, y, z, yaw)
            return Triple(p.cellX, p.cellY, p.cellZ)
        }
    }
}
