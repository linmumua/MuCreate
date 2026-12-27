package com.linmumua.mucreate.listener

import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.sail.SailCarrier
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockPhysicsEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.Event
import org.bukkit.inventory.EquipmentSlot

/**
 * 帆的**专用**锁定与拆除归属监听器。
 *
 * ## 只接管登记为帆的格子
 *
 * 所有权判据**唯一**是 [SailCarrier.probe]（CE 自定义方块 id + `normal` 属性），
 * 不是方块形状、也不是「看起来像活版门」。因此本监听器不会接管全服普通活版门：
 * 普通活版门 `probe` 返回 null，这里一律放手。
 *
 * ## 放置不在这里
 *
 * 帆的放置**只有一条链**：[com.linmumua.mucreate.listener.BlockBehaviorListener] 的
 * `PlaceByPreview` → [com.linmumua.mucreate.preview.SailPreviewPlacement.place]
 * （快照解析 + 扣物品都在那里，且失败也消费事件，不放行给 CE 原生放置）。
 * 本监听器**刻意不调用** `SailCarrier.place`：两条链同时放置会双重扣物品、
 * 且落点各按各的算法算，与预览不一致。
 *
 * ## 锁定
 *
 * 帆的形态由方块自身的 `normal` 属性决定，红石、流体、活塞都不应该改它：
 * - 活塞推/拉涉及帆格 → 取消；
 * - 流体流入帆格 → 取消；
 * - 帆格自身的物理更新（相邻方块变化引起的形态重算）→ 取消。
 *
 * @author linmumua
 */
class SailLockListener : Listener {

    // ---------------------------------------------------------------- 放置 / 拆除

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    fun onRightClick(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return
        // 已被别的链路消费（例如 [BlockBehaviorListener] 的帆预览放置链）就不再插手，
        // 否则同一次右键会被两条链各处理一遍。
        if (event.isCancelled) return
        val block = event.clickedBlock ?: return
        val player = event.player
        // 放置**只**归 A7 的 SailPreviewPlacement（快照 = 唯一放置链，扣物品也在那里）。
        // 本监听器刻意不调用 SailCarrier.place：两条链同时放置会造成双重扣物品、
        // 且落点各按各的算法，与预览不一致。这里只负责「拆除归属」与「锁定」。
        val clicked = SailCarrier.probe(block) ?: return
        val held = CeItemId.of(player.inventory.itemInMainHand)
        // 空手 + 潜行 点帆 → 拆掉（掉回身份物品）。这是本监听器独占的拆除入口，
        // 取消事件以免后续链路在已消失的格上再做事。
        if (held == null && player.isSneaking) {
            if (SailCarrier.remove(block.world, block.x, block.y, block.z, dropItem = true)
                is SailCarrier.RemoveResult.Removed
            ) {
                event.setUseInteractedBlock(Event.Result.DENY)
                event.isCancelled = true
            }
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        val block = event.block
        if (SailCarrier.probe(block) == null) return
        // 帆是载体方块，原版破坏会掉铁活版门；必须改走身份掉落
        event.isCancelled = true
        SailCarrier.remove(block.world, block.x, block.y, block.z, dropItem = true)
    }

    // ---------------------------------------------------------------- 锁定

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        if (event.blocks.any { SailCarrier.isCarrier(it) }) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        if (event.blocks.any { SailCarrier.isCarrier(it) }) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onFluidFlow(event: BlockFromToEvent) {
        if (SailCarrier.isCarrier(event.block) || SailCarrier.isCarrier(event.toBlock)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPhysics(event: BlockPhysicsEvent) {
        // 只拦帆格自己的形态重算：相邻方块变化不该把帆改成别的形状
        if (SailCarrier.isCarrier(event.block)) event.isCancelled = true
    }
}
