package com.linmumua.mucreate.machine.logistics

import org.bukkit.World
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack

/**
 * 机械臂取放点的世界实现（[ArmCycle.Point]）。
 *
 * 按格子的登记身份分派：置物台 → 台面物品；传送带 → 该格上的带内物品（[BeltItems]）/ 往该格放物品；
 * 漏斗 → 漏斗背后的容器；其它 → 该格的原版容器。不归当前区域线程的格当作"没货、放不下"。
 *
 * 机械臂一次取一组（Create 同口径：`extract(slot, 64)`）。
 *
 * @author linmumua
 */
object ArmPoints {

    private object Dead : ArmCycle.Point<ItemStack> {
        override fun peek(): ItemStack? = null
        override fun extract(): ItemStack? = null
        override fun canAccept(item: ItemStack) = false
        override fun insert(item: ItemStack): ItemStack = item
    }

    fun of(world: World, p: BPos): ArmCycle.Point<ItemStack> {
        if (!LogisticsWorld.owned(world, p.x, p.z)) return Dead
        return when {
            p in LogisticsStore.depots -> DepotPoint(world, p)
            LogisticsStore.beltAt(p) != null -> BeltPoint(world, p)
            LogisticsStore.funnels.containsKey(p) ->
                LogisticsModule.funnelInventoryAt(world, p)?.let { InventoryPoint(it) } ?: Dead
            else -> LogisticsWorld.inventoryAt(world, p.x, p.y, p.z)?.let { InventoryPoint(it) } ?: Dead
        }
    }

    /** 该格能否被选作机械臂取放点。 */
    fun isSelectable(world: World, p: BPos): Boolean =
        LogisticsStore.kindAt(p) != null || LogisticsWorld.inventoryAt(world, p.x, p.y, p.z) != null

    private class DepotPoint(val world: World, val p: BPos) : ArmCycle.Point<ItemStack> {
        override fun peek() = LogisticsWorld.depotItem(world, p)
        override fun extract(): ItemStack? = LogisticsWorld.depotItem(world, p)?.also { LogisticsWorld.setDepotItem(world, p, null) }
        override fun canAccept(item: ItemStack) = LogisticsWorld.canInsertDepot(world, p, item)
        override fun insert(item: ItemStack) = LogisticsWorld.insertDepot(world, p, item)
    }

    private class BeltPoint(val world: World, val p: BPos) : ArmCycle.Point<ItemStack> {
        override fun peek() = BeltItems.peek(world, p)
        override fun extract(): ItemStack? = BeltItems.take(world, p, 1).firstOrNull()
        override fun canAccept(item: ItemStack) = BeltItems.canAccept(world, p, item)

        /** 堆叠口径：只交进带内的那部分，放不下的作为余量还给机械臂（不丢）。 */
        override fun insert(item: ItemStack): ItemStack? {
            val moved = BeltItems.insert(world, p, item)
            if (moved <= 0) return item
            return if (moved >= item.amount) null else item.clone().also { it.amount = item.amount - moved }
        }
    }

    private class InventoryPoint(val inv: Inventory) : ArmCycle.Point<ItemStack> {
        override fun peek(): ItemStack? = LogisticsWorld.firstStack(inv).takeIf { it >= 0 }?.let { inv.getItem(it) }
        override fun extract() = LogisticsWorld.extract(inv, 64)
        override fun canAccept(item: ItemStack) = LogisticsWorld.canInsert(inv, item)
        override fun insert(item: ItemStack) = LogisticsWorld.insert(inv, item)
    }
}
