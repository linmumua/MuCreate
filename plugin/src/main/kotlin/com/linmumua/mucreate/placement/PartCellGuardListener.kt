package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.CeItemId
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockPlaceEvent

/**
 * [PartCellGuard] 的 Bukkit 接线：落点格本身是传动件（会被覆盖）→ 取消放置；
 * 贴着传动件放到相邻格照常放行（树叶载体不可替换，原版落点就是相邻格）。
 *
 * 只挂 [BlockPlaceEvent]（LOW，ignoreCancelled）：
 * - 手持传动件时不读锚点表兜底，CE 原生放置链与 [BlockPlacement.placeAt]
 *   的预览落点流程都不受影响；
 * - 交互（摇曲柄、数值框、机器 GUI）不产生 BlockPlaceEvent，不受影响。
 *
 * @author linmumua
 */
class PartCellGuardListener : Listener {

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        val held = CeItemId.of(event.itemInHand)
        // 锚点表兜底只给非传动件用：手持传动件时若撞上残留锚点（StaleCellHealer 尚未清理），
        // 不能在这里把原有齿轮放置流程挡掉，交给 PlacementRules / cellAt 原有口径。
        val replaced = partIdOf(event.blockReplacedState.blockData)
            ?: if (PartCellGuard.isKineticItem(held)) null else registeredPartAt(event.block)
        val verdict = PartCellGuard.decide(replaced)
        if (verdict == PartCellGuard.Verdict.ALLOW) return
        event.isCancelled = true
        MuCreatePlugin.plugin.logger.fine(
            "[guard] ${event.player.name} 放置 ${event.blockPlaced.type} 被拒：$verdict replaced=$replaced",
        )
    }

    private fun partIdOf(data: BlockData): String? {
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(data) }.getOrNull() ?: return null
        val id = runCatching { state.owner().value().id().asString() }.getOrNull() ?: return null
        return BlockPlacement.partId(id)
    }

    /** CE 状态读不到时退回锚点表（只看宿主槽位）。 */
    private fun registeredPartAt(block: Block): String? =
        runCatching { MuCreatePlugin.registry.gearAt(block.world.name, block.x, block.y, block.z)?.type?.id }.getOrNull()
}
