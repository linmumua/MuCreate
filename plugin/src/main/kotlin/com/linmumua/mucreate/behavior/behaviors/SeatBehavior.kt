package com.linmumua.mucreate.behavior.behaviors

import com.linmumua.mucreate.behavior.BlockBehavior
import com.linmumua.mucreate.behavior.BehaviorContext

/**
 * 座椅类方块：颜色座椅（`*_seat`）。
 *
 * 状态：
 * - **未实现**：真正的「坐」（生成载具实体 / 把玩家挂到座位锚点 / 退出时弹起）。
 *   这部分需要处理 CE 家具根实体与乘客关系（参见知识库里 CE 家具区块卸载导致座椅失效的坑），
 *   不属于本阶段，因此这里**不做任何伪造的坐姿**。
 * - **右键静默**：不向聊天栏发送任何提示（原「可以坐，坐的逻辑待实现」的回显已取消）。
 *   右键依旧被消费（[onInteract] 返回 `true`），只是玩家看不到文字。
 *
 * @author linmumua
 */
class SeatBehavior : BlockBehavior {

    /** 座椅没有固定 id 清单（按颜色/材质任意扩展），全部靠后缀规则认领。 */
    override val ids: Set<String> = emptySet()

    override fun matches(blockId: String): Boolean = blockId.endsWith("_seat") || blockId == "seat"

    /** 座椅放置时不生成任何实体：坐姿逻辑未实现，提前 spawn 只会留下无人回收的载具。 */
    override fun onPlaced(ctx: BehaviorContext) {
        // 有意留空
    }

    /**
     * 右键座椅：暂时没有任何动作，也不发任何聊天提示。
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
