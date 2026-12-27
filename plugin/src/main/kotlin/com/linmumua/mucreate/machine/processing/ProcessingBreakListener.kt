package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.machine.core.ProcessingKey
import com.linmumua.mucreate.machine.core.ProcessingProgressStore
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener

/**
 * 加工机器被破坏时收尾：清进度 + 石磨掉落内部库存。
 *
 * ## 为什么单独一个监听器
 *
 * 任务要求「提供 onRemoved 钩子，接 BlockBehavior.onRemoved」。石磨的
 * [MillstoneBehavior.onRemoved] 已经实现了掉落逻辑，但**现有的破坏链路**
 * （`CustomBlockListener.onBreak → BlockPlacement.unregister`）并不派发
 * `BlockBehavior.onRemoved` —— 它只清外壳 / 旋转层 / 锚点。
 *
 * 为了不改动任何已有文件，本模块自带一个监听器补上这一步：CE 的
 * `CustomBlockBreakEvent` 在方块所在 region 线程派发（与 `CustomBlockListener`
 * 同一来源），所以可以直接读写世界。
 *
 * ## 不会与未来的统一派发重复扣物品
 *
 * [MillstoneInventoryStore.drain] 取出即从 map 删除，第二次调用返回空表。
 * 即便将来破坏链路也开始统一派发 `onRemoved`，重复触发也只是空转，不会掉两份。
 *
 * @author linmumua
 */
class ProcessingBreakListener : Listener {

    /** 本模块关心的 CE 方块 id（不含命名空间）。 */
    private val ids: Set<String> = setOf(
        GearType.CRUSHING_WHEEL.id,
        GearType.MILLSTONE.id,
        GearType.MECHANICAL_PRESS.id,
        GearType.MECHANICAL_MIXER.id,
    )

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: CustomBlockBreakEvent) {
        val blockId = event.customBlock().id().asString().substringAfter(':')
        if (blockId !in ids) return
        val location = event.location()
        val world = location.world ?: return
        val ctx = BehaviorContext(world.name, location.blockX, location.blockY, location.blockZ, blockId)

        if (blockId == GearType.MILLSTONE.id) {
            // 石磨：掉落内部库存 + 清进度，全在 onRemoved 里
            ProcessingMachines.millstoneBehavior.onRemoved(ctx)
        } else {
            // 其余机器只清进度（它们不持有需要掉落的库存）
            ProcessingProgressStore.clear(
                ProcessingKey(world.name, location.blockX, location.blockY, location.blockZ),
            )
        }
    }
}
