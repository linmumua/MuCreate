package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import org.bukkit.block.Block
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockPhysicsEvent
import org.bukkit.event.block.BlockRedstoneEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent

/**
 * 红石 / 水流变化 → 重采样相关动力部件 → 重算传动网。
 *
 * 关注对象：离合器、换挡器、可调链盒（红石），水车 / 大型水车（轮缘水）。
 * 判断"这一格跟我们有没有关系"只查一次 [com.linmumua.mucreate.model.TrackerRegistry.anchorsWatching]
 * 的哈希索引，所以 BlockPhysicsEvent 这种高频事件的开销只是一次查表。
 *
 * 为什么不在事件里直接读充能：事件触发时新状态还没落地（BlockRedstoneEvent 的新电流、
 * BlockFromToEvent 的新水块都在事件之后才写进世界），所以统一延后 1 tick 采样。
 *
 * Folia：这些事件都在拥有该方块的 region 线程上派发；重采样再由
 * [RegionDispatcher.runLaterAt] 调度到**锚点**所在区块的 region 线程，读方块只在那里做。
 *
 * @author linmumua
 */
class KineticEnvironmentListener : Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRedstone(event: BlockRedstoneEvent) {
        if (event.oldCurrent == event.newCurrent) return
        touch(event.block)
    }

    /** 红石源（拉杆、按钮、红石块被放下等）只会触发邻居更新，不一定有 BlockRedstoneEvent。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPhysics(event: BlockPhysicsEvent) {
        touch(event.block)
        if (event.sourceBlock != event.block) touch(event.sourceBlock)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFlow(event: BlockFromToEvent) {
        touch(event.toBlock)
        touch(event.block)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        touch(event.block)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) {
        touch(event.block)
    }

    private fun touch(block: Block) {
        val watchers = MuCreatePlugin.registry.anchorsWatching(block.world.name, block.x, block.y, block.z)
        if (watchers.isEmpty()) return
        watchers.forEach(MuCreatePlugin.registry::requestResample)
    }
}
