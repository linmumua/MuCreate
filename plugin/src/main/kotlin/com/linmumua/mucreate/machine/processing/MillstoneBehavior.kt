package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.behavior.BlockBehavior
import com.linmumua.mucreate.machine.core.ProcessingKey
import com.linmumua.mucreate.machine.core.ProcessingProgressStore
import org.bukkit.Bukkit
import org.bukkit.GameMode

/**
 * 石磨的右键交互与拆除掉落。
 *
 * ## 交互口径（对标 Create 的 `MillstoneBlock.onUse`）
 *
 * - **手上拿着能磨的东西** → 放进输入槽（放多少取决于槽位余量）；
 * - **其它情况（空手 / 拿着磨不了的东西）** → 掏走产物槽。
 *
 * 为什么"拿着磨不了的东西"也走掏取而不是什么都不做：玩家手上几乎总有东西，
 * 若要求必须空手才能取产物，实际体验是"石磨经常点不动"。Create 本身也是
 * 先试插入、插不进就当取出。
 *
 * ## 注册顺序（重要）
 *
 * `DrivetrainBehavior` 的 [BlockBehavior.ids] 里已经包含 `millstone`，
 * 而 [com.linmumua.mucreate.behavior.BehaviorRegistry] 的优先级**由注册顺序决定**
 * （先注册者独占该 id，后注册者连显式表都进不去）。
 * 所以本行为必须在 `DrivetrainBehavior` **之前** `register`，
 * 否则右键会被传动行为吃掉，石磨永远收不到交互。
 *
 * ## 不发聊天提示
 *
 * 全程不向玩家发送任何消息：动作结果靠物品进出背包直接可见，
 * 而本项目约定不新增硬编码的中文聊天提示。
 *
 * @author linmumua
 */
class MillstoneBehavior : BlockBehavior {

    override val ids: Set<String> = setOf("millstone")

    /** 放置时不需要做任何事：传动网重算由既有放置链路负责，库存懒创建。 */
    override fun onPlaced(ctx: BehaviorContext) = Unit

    /**
     * 右键：先试放入，失败则取出产物。
     *
     * @return 恒 true —— 石磨的右键永远由它自己消费，不能让后续逻辑再去放方块。
     */
    override fun onInteract(ctx: BehaviorContext): Boolean {
        val player = ctx.player ?: return true
        val key = ProcessingKey(ctx.world, ctx.x, ctx.y, ctx.z)

        val hand = player.inventory.itemInMainHand
        val canMill = hand.type.isItem &&
            hand.amount > 0 &&
            ProcessingDriver.millingRecipe(hand.type) != null

        if (canMill) {
            val moved = MillstoneInventoryStore.insert(key, hand)
            if (moved > 0) {
                // 创造模式不扣物品，与原版容器交互口径一致
                if (player.gameMode != GameMode.CREATIVE) {
                    hand.amount -= moved
                    // 显式写回主手：部分平台 getItemInMainHand 返回的是引用、
                    // 部分返回副本，只改局部变量在后者上等于没扣，会把物品"复制"出来。
                    player.inventory.setItemInMainHand(if (hand.amount <= 0) null else hand)
                }
                return true
            }
            // 插不进去（满了/类型不符）：退化成取产物，避免右键"没反应"
        }

        val output = MillstoneInventoryStore.takeOutput(key) ?: return true
        // 背包塞不下的部分掉在玩家脚下，不能静默销毁
        player.inventory.addItem(output).values.forEach { leftover ->
            player.world.dropItemNaturally(player.location, leftover)
        }
        return true
    }

    /**
     * 被拆除：把内部物品全部掉在原地，并清掉加工进度。
     *
     * 不掉落就等于玩家往里塞的一叠小麦凭空消失 —— 这是最不可接受的那类数据丢失。
     * 掉落点取方块中心（+0.5），否则物品会卡在相邻方块里。
     */
    override fun onRemoved(ctx: BehaviorContext) {
        val key = ProcessingKey(ctx.world, ctx.x, ctx.y, ctx.z)
        ProcessingProgressStore.clear(key)

        val leftovers = MillstoneInventoryStore.drain(key)
        if (leftovers.isEmpty()) return
        // 本钩子已在拥有该坐标的 region 线程上（见 BlockBehavior 的线程约定），可直接写世界
        val world = Bukkit.getWorld(ctx.world) ?: return
        val center = world.getBlockAt(ctx.x, ctx.y, ctx.z).location.add(0.5, 0.5, 0.5)
        leftovers.forEach { stack ->
            if (stack.amount > 0) world.dropItemNaturally(center, stack)
        }
    }
}
