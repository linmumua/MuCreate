package com.linmumua.mucreate.machine.world

import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.behavior.BlockBehavior
import org.bukkit.Bukkit
import org.bukkit.inventory.ItemStack

/**
 * 机械手右键：手里有东西且机械手空 → 整组放入；空手且机械手有东西 → 取出到手上。
 * 其余情况（两边都有 / 两边都空）只消费右键，不做事。
 *
 * **必须先于 `DrivetrainBehavior` 注册**：`deployer` 也在 GearType 的 id 表里，
 * `BehaviorRegistry` 以先注册者为准。
 *
 * 注意：手持传动件（GearType 物品）时右键走放置预览路由，不会到达这里。
 *
 * @author linmumua
 */
class WorldDeployerBehavior : BlockBehavior {

    override val ids: Set<String> = setOf("deployer")

    override fun onPlaced(ctx: BehaviorContext) {}

    override fun onInteract(ctx: BehaviorContext): Boolean {
        val player = ctx.player ?: return false
        val world = Bukkit.getWorld(ctx.world) ?: return false
        val hand = player.inventory.itemInMainHand
        val stored = WorldDeployerStore.peek(world, ctx.x, ctx.y, ctx.z)
        when {
            !hand.type.isAir && stored == null -> {
                WorldDeployerStore.put(world, ctx.x, ctx.y, ctx.z, hand.clone())
                player.inventory.setItemInMainHand(ItemStack.empty())
            }
            hand.type.isAir && stored != null -> {
                WorldDeployerStore.put(world, ctx.x, ctx.y, ctx.z, null)
                player.inventory.setItemInMainHand(stored)
            }
        }
        return true
    }
}
