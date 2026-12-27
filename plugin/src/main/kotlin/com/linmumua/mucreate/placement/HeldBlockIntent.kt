package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.CeItemId
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.item.behavior.BlockItem
import org.bukkit.inventory.ItemStack

/**
 * 右键传动件时「手持物是不是要放一个普通方块」（判定为纯函数，可单测）。
 *
 * 为什么需要它：传动件的方块行为（[com.linmumua.mucreate.behavior.behaviors.DrivetrainBehavior.onInteract]）
 * 几乎总是返回 true（摇曲柄 / 未接入传动网都消费右键），两处派发入口据此 cancel 事件：
 * - `BlockBehaviorListener`（PlayerInteractEvent NORMAL）cancel 后原版放置与 CE 的 HIGHEST 放置入口都不再执行；
 * - `CustomBlockListener.onInteract`（CustomBlockInteractEvent）cancel 后 CE 同样不再用物品。
 * 结果就是手持石头 / 木板 / CE 普通方块点传动件的面，什么都放不下。
 *
 * 规则：手持的是**可放置的方块**且**不是传动件** → 这一下右键属于放置，不派发方块行为、不 cancel，
 * 交给原版 / CE 放到点击面外侧的相邻格（落点是传动件格时仍由 [PartCellGuard] 拒绝）。
 * 手持传动件走原有预览放置路径，不经过这里；空手 / 工具 / 非方块物品照旧派发行为。
 *
 * @author linmumua
 */
object HeldBlockIntent {

    /**
     * @param heldIsPlaceableBlock 手持物能放成方块（原版方块物品，或 CE 的 block_item）
     * @param heldCeId 手持物的 create CE id（非 create 为 null）
     */
    fun placesPlainBlock(heldIsPlaceableBlock: Boolean, heldCeId: String?): Boolean =
        heldIsPlaceableBlock && !PartCellGuard.isKineticItem(heldCeId)

    /** Bukkit 接线：读物品后套用 [placesPlainBlock]。 */
    fun placesPlainBlock(item: ItemStack?): Boolean {
        if (item == null || item.type.isAir || item.amount <= 0) return false
        return placesPlainBlock(isPlaceableBlock(item), CeItemId.of(item))
    }

    private fun isPlaceableBlock(item: ItemStack): Boolean {
        // CE 物品按其行为判定：材质常是 paper（不是原版方块），但 block_item 能放方块；
        // 家具 / 工具类 CE 物品不是 BlockItem，仍走交互。
        val ce = runCatching { CraftEngineItems.byItemStack(item) }.getOrNull()
        if (ce != null) return runCatching { ce.behavior() is BlockItem }.getOrDefault(false)
        return item.type.isBlock
    }
}
