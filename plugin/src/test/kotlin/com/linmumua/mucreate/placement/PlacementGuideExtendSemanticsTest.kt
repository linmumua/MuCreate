package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 延伸点击的「吞不吞这次右键」语义测试。
 *
 * 回归背景：`tryExtend` 曾经在「命中引导但没放下去」时也返回 true，
 * `BlockBehaviorListener` 据此取消 `PlayerInteractEvent`，
 * 于是传动件上的右键交互（摇曲柄 / 转速回显 / 打开存储 / 坐下）全部失效——
 * 玩家看到的现象就是「右键只有放置」。
 *
 * 这里钉死两条线：
 * 1. 拒绝分支（手持物不符 / 摆放规则不过）必须判定为拒绝，且**不消费点击**；
 * 2. 只有放置回调真的返回 true 才允许消费点击。
 *
 * 拒绝是静默的：本链路不再向聊天栏输出任何文字，因此这里只断言「拒绝与否」这一分支结论，
 * 不再断言文案内容（文案已不属于行为契约）。
 *
 * 全部不碰服务器：拒绝判定是纯函数，放置结果直接以布尔传入。
 * 「改坏哪一行会变红」见每个用例的注释。
 *
 * @author linmumua
 */
class PlacementGuideExtendSemanticsTest {

    /** 小齿轮的 CE id，用作锚点与手持物的对照值。 */
    private val cogwheel = "cogwheel"

    /** 另一种方块，用来制造「手持物不匹配」。 */
    private val shaft = "shaft"

    /**
     * 手持物不匹配：必须拒绝，且不能吞点击。
     *
     * 改坏 `isExtendRefused` 里的 `heldCeId != anchorCeId` 一行（改成 ==，或直接返回 false），
     * 本用例立刻变红。
     *
     * 同时验证 verdict 是惰性的：手持物都不匹配时若还去查摆放规则，
     * 这里的 [fail] 会直接把测试打红（也就顺带钉住了「拒绝时不做无谓的 6 次邻居查询」）。
     */
    @Test
    fun `手持物不匹配时拒绝延伸且不消费点击`() {
        val refused = isExtendRefused(heldCeId = shaft, anchorCeId = cogwheel) {
            fail("手持物不匹配时应短路，不应再求值摆放规则")
        }

        assertTrue(refused, "手持物不匹配必须判为拒绝")
        assertFalse(ExtendOutcome.Refused.consumesClick, "拒绝分支绝不能吞掉这次右键")
    }

    /**
     * 摆放规则不通过：同样判为拒绝。
     *
     * 改坏 `isExtendRefused` 里的 `!verdict().allowed` 一行（改成恒 false），本用例变红。
     */
    @Test
    fun `摆放规则拒绝时判定为拒绝且不消费点击`() {
        val verdict = PlacementRules.Verdict(false, "§c旁边是大齿轮，不能正对着贴齿轮")

        val refused = isExtendRefused(heldCeId = cogwheel, anchorCeId = cogwheel) { verdict }

        assertTrue(refused, "规则引擎拒绝时必须判为拒绝")
        assertFalse(ExtendOutcome.Refused.consumesClick, "规则拒绝时世界没有任何变更，不能吞右键")
    }

    /**
     * 手持物匹配且规则通过：放行到真正的放置阶段（判定为不拒绝）。
     *
     * 这条与第一条互为反向：只要有人把判定改成「一律拒绝」，这里变红。
     */
    @Test
    fun `手持物匹配且规则通过时放行到放置阶段`() {
        val refused = isExtendRefused(heldCeId = cogwheel, anchorCeId = cogwheel) {
            PlacementRules.Verdict.OK
        }

        assertFalse(refused, "前置条件全过时不应判为拒绝，否则延伸放置永远不生效")
    }

    /**
     * 用真实的 [PlacementRules] 跑一遍：正交相邻的大齿轮会让校验失败，
     * 整体判定必须落到「拒绝」。
     *
     * 这条把「规则引擎 → 准入判定」串起来，防止将来 PlacementRules 改了语义、
     * 而这里还假设它永远通过。
     */
    @Test
    fun `真实摆放规则拒绝大齿轮并排时整体判定为拒绝`() {
        // 放置轴 X：方向 (0,1,0) 不属于自己的轴，会被校验；
        // 该邻居是大齿轮、轴 Z（不与接触方向 Y 同轴）→ 命中「大齿轮半径 2×，正交并排必穿插」。
        val verdict = PlacementRules.validate(GearType.SMALL, GearAxis.X) { dx, dy, dz ->
            if (dx == 0 && dy == 1 && dz == 0) PlacementRules.Placed(GearType.LARGE, GearAxis.Z) else null
        }
        assertFalse(verdict.allowed, "前置条件：这条邻居组合必须被 PlacementRules 拒绝")

        val refused = isExtendRefused(heldCeId = cogwheel, anchorCeId = cogwheel) { verdict }

        assertTrue(refused, "真实规则拒绝时必须判为拒绝")
        assertFalse(ExtendOutcome.Refused.consumesClick)
    }

    /**
     * 「是否吞点击」的唯一口径：只有 [ExtendOutcome.Placed] 为 true。
     *
     * 改坏 `ExtendOutcome.consumesClick` 一行（例如写成 `this != NotGuide`，
     * 这正好是历史 bug 的语义），本用例变红。
     */
    @Test
    fun `只有真正放置成功才消费点击`() {
        assertTrue(ExtendOutcome.Placed.consumesClick, "放置成功必须取消原事件，避免 CE 重复放置")

        assertFalse(ExtendOutcome.Refused.consumesClick, "拒绝 = 什么都没发生 = 不能吞右键")
        assertFalse(ExtendOutcome.NotGuide.consumesClick, "与引导无关的点击更不能被吞")
    }

    /**
     * 放置回调返回 false（例如跨区域早退、CE 放置失败）不能被当成「已处理」。
     *
     * 改坏 `outcomeAfterPlace` 一行（无条件返回 Placed），本用例变红。
     */
    @Test
    fun `放置回调失败不能被当成已处理`() {
        assertEquals(ExtendOutcome.Placed, outcomeAfterPlace(true))
        assertEquals(ExtendOutcome.Refused, outcomeAfterPlace(false))

        assertFalse(outcomeAfterPlace(false).consumesClick, "没放下去就没有资格吞掉这次右键")
    }
}
