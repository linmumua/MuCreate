package com.linmumua.mucreate.placement

import com.linmumua.mucreate.placement.PartCellGuard.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 传动件格子守卫。
 *
 * 需求口径：普通方块可以贴着齿轮 / 传动杆摆（落点是相邻格），但任何放置都不能覆盖传动件所在格。
 * 手持传动件的落点由放置助手 + 预览决定，守卫不能改变那条路径。
 */
class PartCellGuardTest {

    @Test
    fun `手持石头点齿轮面放行，落点是相邻格`() {
        // 传动件载体是树叶（不可替换），原版落点 = 被点方块沿点击面偏移一格，该格不是传动件 → replaced 为 null
        assertEquals(Verdict.ALLOW, PartCellGuard.decide(replacedPartId = null))
    }

    @Test
    fun `落点为传动件格被拒绝，无论原来是哪种传动件`() {
        assertEquals(Verdict.DENY_REPLACE_PART, PartCellGuard.decide("cogwheel"))
        assertEquals(Verdict.DENY_REPLACE_PART, PartCellGuard.decide("large_cogwheel"))
        assertEquals(Verdict.DENY_REPLACE_PART, PartCellGuard.decide("shaft"))
    }

    @Test
    fun `手持齿轮路径不受影响`() {
        // 手持传动件被识别出来，监听器据此跳过锚点表兜底，残留锚点不会挡住原有齿轮放置
        assertTrue(PartCellGuard.isKineticItem("cogwheel"))
        assertTrue(PartCellGuard.isKineticItem("large_cogwheel"))
        assertTrue(PartCellGuard.isKineticItem("shaft"))
        // 手持齿轮落到空格（助手已保证不重叠）照常放行
        assertEquals(Verdict.ALLOW, PartCellGuard.decide(null))
    }

    @Test
    fun `非传动件物品不会被当成传动件`() {
        assertFalse(PartCellGuard.isKineticItem(null))
        assertFalse(PartCellGuard.isKineticItem("honey"))
    }
}
