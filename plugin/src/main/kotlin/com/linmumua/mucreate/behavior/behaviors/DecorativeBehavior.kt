package com.linmumua.mucreate.behavior.behaviors

import com.linmumua.mucreate.behavior.BlockBehavior
import com.linmumua.mucreate.behavior.BehaviorContext

/**
 * 装饰/未分类家具的兜底行为：窗户、栏杆、门、梯子、脚手架、支柱、邮箱、
 * 霓虹管、风帆、桌布、玻璃、支架等「看得见但暂时没功能」的 CE 家具。
 *
 * 状态：
 * - **未实现**：任何交互功能（这些方块本来也没有）。
 * - **右键静默**：不向聊天栏发送任何提示（原「中文名 + id」的回显已取消），
 *   也不消费交互（[onInteract] 返回 `false`）。
 *
 * id 来源由调用方传入（运行期取自 `FurnitureCatalog`，即打进 jar 的 CE 配置本身），
 * 本类**不自己维护 id 清单**：手写清单会随 CE 配置增删而失真，
 * 且 261 个生成 id 逐个抄进代码没有任何收益。
 *
 * @author linmumua
 */
class DecorativeBehavior(
    override val ids: Set<String> = emptySet(),
    /**
     * CE 家具中文名的解析器。原本只用于拼右键标题，回显取消后不再参与任何逻辑；
     * 参数保留是因为注册点在 `MuCreatePlugin`，删它会连带改那个文件（不在本次改动范围内）。
     */
    nameOf: (String) -> String? = { null },
) : BlockBehavior {

    /** 装饰方块放置时无事可做：没有 tracker、没有数据、没有调度。 */
    override fun onPlaced(ctx: BehaviorContext) {
        // 有意留空
    }

    /**
     * 什么都不做，也不消费交互（返回 false）。
     *
     * 装饰方块不拦截原版行为：手上拿着方块右键时仍然应该正常放置，
     * 强行取消会让整套家具周围变得"粘手"。
     */
    override fun onInteract(ctx: BehaviorContext): Boolean {
        // 不发任何提示，也不拦截原版交互（改造前无论有没有玩家都返回 false）
        return false
    }
}
