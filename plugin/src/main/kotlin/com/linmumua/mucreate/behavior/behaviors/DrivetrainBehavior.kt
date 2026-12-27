package com.linmumua.mucreate.behavior.behaviors

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.behavior.BlockBehavior
import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.gear.GearNetwork
import com.linmumua.mucreate.gear.GearType

/**
 * 传动件行为：齿轮 / 大齿轮 / 传动杆 / 齿轮箱及其 encased 变体。
 *
 * 状态：
 * - **已实现**：`onPlaced` / `onRemoved` 触发整网重算；`onInteract` 只做「摇手摇曲柄」，
 *   并对被右键的传动件照原样求解一次转速（数据来自 [GearNetwork]）。
 * - **不回显**：右键不向聊天栏输出任何文字（转速、方向、环形冲突、未接入传动网都不打印），
 *   求解与返回值语义保持不变。
 * - **未实现**：应力（stress）相关的过载/卡死停机。
 *
 * 关于 `onPlaced` / `onRemoved` 的调用点：目前的放置链路在
 * `PlacementListener` 里已直接调用 `TrackerRegistry.recomputeGearNetwork`，
 * 破坏链路尚未接入世界事件，所以这两个钩子暂时没有外部调用者。
 * 它们不是空壳 —— 逻辑与现有链路一致，等统一派发接上后即可复用，
 * 届时可以删掉 `PlacementListener` 里那一行重复调用。
 *
 * @author linmumua
 */
class DrivetrainBehavior : BlockBehavior {

    /** 四个基础件来自 [GearType]；encased 变体走 [matches] 的后缀规则。 */
    override val ids: Set<String> = GearType.entries.map { it.id }.toSet()

    override fun matches(blockId: String): Boolean =
        blockId in ids ||
            // 各材质外壳齿轮箱：andesite_/brass_ 等前缀 + 固定后缀，新增材质不必改代码
            blockId.endsWith("_encased_cogwheel") ||
            blockId.endsWith("_encased_large_cogwheel") ||
            blockId.endsWith("_encased_shaft")

    override fun onPlaced(ctx: BehaviorContext) {
        MuCreatePlugin.registry.recomputeGearNetwork(ctx.world)
    }

    override fun onRemoved(ctx: BehaviorContext) {
        MuCreatePlugin.registry.recomputeGearNetwork(ctx.world)
    }

    /**
     * 右键传动件：只做「摇手摇曲柄」和一次转速求解，**不打印任何文字**。
     *
     * 每次查询都按整网重算，而不是读缓存：转速由「链路源」决定，
     * 缓存值会在相邻件变化后失真。
     */
    override fun onInteract(ctx: BehaviorContext): Boolean {
        // 没有玩家（自动化触发）就没有「摇」这个动作，与改造前一样返回 false
        if (ctx.player == null) return false

        // 手摇曲柄：右键就是"摇一下"，把源转速顶到基准值的两倍并维持几秒。
        //
        // 两种形态都要认：
        // 1. 独立放置的曲柄：坐标上登记的就是 CRANK；
        // 2. 吸附在转动件上的曲柄：坐标上是宿主（齿轮/传动杆/齿轮箱），曲柄在
        //    **挂载槽位**里。吸附后右键宿主就是摇曲柄，和 Create 的手感一致。
        val placed = MuCreatePlugin.registry.gearAt(ctx.world, ctx.x, ctx.y, ctx.z)
        val mountedCrank = MuCreatePlugin.registry.crankAt(ctx.world, ctx.x, ctx.y, ctx.z)
        if (mountedCrank != null || placed?.type == GearType.CRANK) {
            // 摇动由 crank() 完成（内部会同步重算整网）。
            // 摇成功与没登记曲柄都不再提示，但两种情况的返回值都与改造前一致：消费这次右键。
            MuCreatePlugin.registry.crank(ctx.world, ctx.x, ctx.y, ctx.z)
            return true
        }

        // 宿主可能同时挂着曲柄：必须按宿主类型挑节点，不能只按坐标取第一条，
        // 否则会把挂载曲柄的类型当成方块类型，求解就作用在错误的节点上。
        val nodes = MuCreatePlugin.registry.gearNodes(ctx.world)
        val node = nodes.firstOrNull {
            it.x == ctx.x && it.y == ctx.y && it.z == ctx.z && (placed == null || it.type == placed.type)
        } ?: nodes.firstOrNull { it.x == ctx.x && it.y == ctx.y && it.z == ctx.z }
        // 该位置未接入传动网（只是静态外观）：同样消费右键，与改造前一致
        if (node == null) return true

        // 每次查询用独立求解器：GearNetwork 的 conflicts() 回报上一次 solve 的结果，
        // 共享实例会被其它线程的求解覆盖
        val network = GearNetwork()
        val speed = network.solve(nodes)[node]
        // 求解结果不再回显：原实现里「求解器没给出结果」与「求解成功」都是 return true，
        // 现在一并落到最后那条返回，右键依旧被消费。
        if (speed == null) return true
        return true
    }
}
