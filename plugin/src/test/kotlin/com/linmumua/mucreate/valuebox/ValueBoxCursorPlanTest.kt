package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 调值面板「拖动不重建菜单」核心纯函数单测：
 * - 数值 → 离散滑块槽位映射（正/负行、桶、往返一致）；
 * - 一次拖动改值的刷新计划（同档位只改数值文本、跨档位切两张图、**永远不重建菜单**）；
 * - 打开时初始槽位来源（仅当前档位为旋钮、其余透明）。
 *
 * 这些断言一旦被改坏（例如有人又把「跟随坐标移动」或「整菜单重建」塞回来），测试会失败。
 */
class ValueBoxCursorPlanTest {

    private val m = ValueBoxMenuMath

    @Test
    fun `档位映射：正负行分组与桶内合并正确`() {
        // 正行从 0 开始，负行紧接其后
        assertEquals(0, m.slotIndexOf(1))
        assertEquals(m.SLOTS_PER_ROW, m.slotIndexOf(-1))
        // 两端
        assertEquals(m.SLOTS_PER_ROW - 1, m.slotIndexOf(ValueBoxBoardMath.MAX_VALUE))
        assertEquals(m.SLOT_COUNT - 1, m.slotIndexOf(-ValueBoxBoardMath.MAX_VALUE))
        // 同一桶（跨度 = CURSOR_STEP）内的不同数值映射到同一槽位
        assertEquals(m.slotIndexOf(1), m.slotIndexOf(1 + m.CURSOR_STEP - 1))
        assertTrue(m.slotIndexOf(1) != m.slotIndexOf(1 + m.CURSOR_STEP))
        // 负值行与正值行同 magnitude 的槽位相差 SLOTS_PER_ROW
        assertEquals(m.slotIndexOf(96) + m.SLOTS_PER_ROW, m.slotIndexOf(-96))
    }

    @Test
    fun `槽位值往返一致：slotValue 与 slotIndexOf 互逆`() {
        for (slot in 0 until m.SLOT_COUNT) {
            assertEquals(slot, m.slotIndexOf(m.slotValue(slot)), "slot=$slot")
        }
    }

    @Test
    fun `拖动计划：同档位只改数值文本、不动槽位、不重建`() {
        val plan = m.dragPlan(1, 3) // 1 与 3 同在一个桶
        assertEquals("3", plan.numberText)
        assertEquals(null, plan.slotToShow)
        assertEquals(null, plan.slotToHide)
        assertFalse(plan.requiresMenuRebuild)
    }

    @Test
    fun `拖动计划：跨档位切图（显示新槽位、隐藏旧槽位）、仍不重建`() {
        val step = m.CURSOR_STEP
        val plan = m.dragPlan(1, 1 + step) // 跨到下一个桶
        assertEquals((1 + step).toString(), plan.numberText)
        assertEquals(m.slotIndexOf(1 + step), plan.slotToShow)
        assertEquals(m.slotIndexOf(1), plan.slotToHide)
        assertFalse(plan.requiresMenuRebuild)
    }

    @Test
    fun `拖动计划：正负换行也算跨档位、仍不重建`() {
        val plan = m.dragPlan(1, -1)
        assertEquals("1", plan.numberText) // 只显示绝对值
        assertEquals(m.slotIndexOf(-1), plan.slotToShow)
        assertEquals(m.slotIndexOf(1), plan.slotToHide)
        assertFalse(plan.requiresMenuRebuild)
    }

    @Test
    fun `拖动计划：任意改值都绝不重建菜单`() {
        val samples = listOf(1, 2, 5, 32, 96, 128, 255, 256, -1, -5, -32, -96, -128, -256)
        for (a in samples) for (b in samples) {
            assertFalse(m.dragPlan(a, b).requiresMenuRebuild, "dragPlan($a,$b) 不应要求重建菜单")
        }
    }

    @Test
    fun `拖动计划：数值文本恒为绝对值`() {
        assertEquals("96", m.dragPlan(1, -96).numberText)
        assertEquals("96", m.dragPlan(1, 96).numberText)
        assertEquals("1", m.dragPlan(1, 0).numberText) // 0 视为 +1
    }

    @Test
    fun `初始槽位字形：仅当前档位为旋钮字形、其余为空`() {
        val value = 96
        val glyph = "\uE07E" // 假设的旋钮字形字符（真实值运行时由 api.resources().image 取得）
        val metas = m.initialSlotMetaValues(glyph, value)
        assertEquals(m.SLOT_COUNT, metas.size)
        val knobSlots = metas.filterValues { it == glyph }.keys
        assertEquals(setOf(m.slotIndexOf(value)), knobSlots)
        assertTrue(metas.filterValues { it == m.SLOT_BLANK }.size == m.SLOT_COUNT - 1)
        // 字形来源映射本身
        assertEquals("", m.SLOT_BLANK)
        // 固定图片路径必须是小写 png（滑块已改 text 节点，但旋钮图片路径仍合法可用于取字形）
        assertTrue(Regex("^/[a-z0-9_/.-]+\\.png$").matches(m.KNOB_IMAGE_SOURCE), m.KNOB_IMAGE_SOURCE)
    }

    @Test
    fun `槽位偏移：同行内随数值增大而右移、正行在负行之上`() {
        // 取同一行相邻两桶
        val a = m.slotOffset(0)
        val b = m.slotOffset(1)
        assertTrue(b.first > a.first, "同槽位行内 x 应随档位增大")
        // 正行在上（画布 y 更大），负行在下
        assertTrue(m.slotOffset(0).second > m.slotOffset(m.SLOTS_PER_ROW).second)
    }
}
