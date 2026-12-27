package com.linmumua.mucreate.behavior.behaviors

import com.linmumua.mucreate.behavior.BlockBehavior
import com.linmumua.mucreate.behavior.BehaviorContext

/**
 * 存储类方块：工具箱（`*_toolbox`）、流体储罐、创造模式储罐、板条箱（`*_crate`）。
 *
 * 状态：
 * - **未实现**：物品/流体的存取。CE 家具不是容器，本插件也没有接管它的物品流转，
 *   所以这里**不做任何伪造的存取**（右键不会真的往里放东西，也不会假装有容量）。
 * - **右键静默**：不向聊天栏发送任何提示（原「这是存储类方块、存取尚未接入」的说明已取消）。
 *   右键依旧被消费（[onInteract] 返回 `true`），只是玩家看不到文字。
 *
 * 为什么保留这个行为而不是什么都不注册：它替这些 id 占住行为归属，
 * 免得它们落到装饰兜底上；等存取真正接进来时，入口也就在这个类里。
 *
 * @author linmumua
 */
class StorageBehavior : BlockBehavior {

    /** 天然就带明确名字的存储件；带颜色前缀的靠 [matches] 的后缀规则。 */
    override val ids: Set<String> = setOf(
        "fluid_tank",
        "creative_fluid_tank",
        "creative_crate",
        "toolbox",
    )

    override fun matches(blockId: String): Boolean =
        blockId in ids || blockId.endsWith("_toolbox") || blockId.endsWith("_crate")

    /** 存储方块放置时不建任何数据结构：容器尚未实现，提前建表只会留下假状态。 */
    override fun onPlaced(ctx: BehaviorContext) {
        // 有意留空
    }

    /**
     * 右键存储类方块：不做任何存取，也不发任何聊天提示。
     *
     * 返回值保持 `true`（消费这次右键）：改造前就是这么返回的，
     * 需求只要求「不再打印文字」，没有要求改变事件是否被消费。
     */
    override fun onInteract(ctx: BehaviorContext): Boolean {
        // 没有玩家（自动化触发）时与改造前一样返回 false
        if (ctx.player == null) return false
        return true
    }
}
