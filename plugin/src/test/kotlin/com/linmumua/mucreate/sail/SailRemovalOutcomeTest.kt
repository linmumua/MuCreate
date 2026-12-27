package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 拆除的**回读判定表**（纯逻辑，不需要服务端）。
 *
 * ## 这些用例保护什么
 *
 * CE 26.8.2 的 `CraftEngineBlocks.remove(Block, boolean)` 实现是
 * 「`isCustomBlock` 为真 → 调 `removeBlock` → 无条件 `return true`」，
 * **不检查方块到底有没有被移除**（A2 的 `BeltCollision.removeCeBlock` 已用实证踩过这个坑）。
 * 如果直接把返回值当成功，就会出现三种实际错法：
 *
 * 1. 报告"已拆除"但世界里还留着帆 → 玩家看到拆不掉的帆，缓存/视觉被清掉后变成空气板；
 * 2. 明明没拆掉却掉了物品 → 刷物品；
 * 3. 该格已被别的方块替换，却被当成"我们拆的"而掉物品 → 玩家白拿一片帆。
 *
 * [SailCarrier.classifyRemoval] 把"回读看到什么"映射成"该怎么收尾"，
 * 本文件把这三条边界逐条钉死。**真实世界行为（remove 是否生效）仍需实机验证**。
 *
 * @author linmumua
 */
class SailRemovalOutcomeTest {

    private val white = SailState(5, 70, 5, SailIdentity.Colored(SailColor.WHITE), SailNormal.UP)

    @Test
    fun `回读仍是同一片帆判定为移除未生效`() {
        // 同一身份 + 同一法线 = 完全没变
        assertEquals(
            SailCarrier.RemovalOutcome.NotRemoved,
            SailCarrier.classifyRemoval(white, white),
        )
        // 值相等即可（不是同一实例也算"没变"）
        val copy = white.copy()
        assertEquals(
            SailCarrier.RemovalOutcome.NotRemoved,
            SailCarrier.classifyRemoval(white, copy),
        )
    }

    @Test
    fun `回读变成另一片帆判定为被替换`() {
        // 别人换了颜色：不是我们拆的，绝不能掉物品
        val red = white.copy(identity = SailIdentity.Colored(SailColor.RED))
        assertEquals(
            SailCarrier.RemovalOutcome.Replaced,
            SailCarrier.classifyRemoval(white, red),
        )
        // 别人只改了法线（例如扳手换向）同样算被替换
        val rotated = white.copy(normal = SailNormal.NORTH)
        assertEquals(
            SailCarrier.RemovalOutcome.Replaced,
            SailCarrier.classifyRemoval(white, rotated),
        )
        // 换成帆框也算替换
        val frame = white.copy(identity = SailIdentity.Frame)
        assertEquals(
            SailCarrier.RemovalOutcome.Replaced,
            SailCarrier.classifyRemoval(white, frame),
        )
    }

    @Test
    fun `回读已不是帆判定为确实移除`() {
        assertEquals(
            SailCarrier.RemovalOutcome.Removed,
            SailCarrier.classifyRemoval(white, null),
        )
    }

    @Test
    fun `三种结论互不重叠`() {
        // 决策表必须覆盖且只覆盖这三种情况，避免将来加分支时把两种结论混在一起
        val outcomes = listOf(
            SailCarrier.classifyRemoval(white, white),
            SailCarrier.classifyRemoval(white, white.copy(identity = SailIdentity.Frame)),
            SailCarrier.classifyRemoval(white, null),
        )
        assertEquals(3, outcomes.toSet().size, "三种回读情况必须映射到三个不同结论")
        assertEquals(
            SailCarrier.RemovalOutcome.entries.toSet(),
            outcomes.toSet(),
            "决策表应覆盖全部 RemovalOutcome",
        )
    }
}
