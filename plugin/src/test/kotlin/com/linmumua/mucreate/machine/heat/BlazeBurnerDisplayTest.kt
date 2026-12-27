package com.linmumua.mucreate.machine.heat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 小烈焰人状态映射的纯逻辑测试。
 *
 * 口径直接钉住 Create `BlazeBurnerRenderer.getBlazeModel`：
 * - SMOULDERING（无燃料）→ inert；
 * - FADING → idle；KINDLED 只有上方有盆（blockAbove）才 active，否则 idle；
 * - SEETHING → super；上方有盆时 super_active。
 */
class BlazeBurnerDisplayTest {

    @Test
    fun `heat level maps to the same partial model as Create`() {
        assertNull(BlazeBurnerDisplay.modelIdFor(HeatLevel.NONE, blockAbove = false))
        assertNull(BlazeBurnerDisplay.modelIdFor(HeatLevel.NONE, blockAbove = true))

        assertEquals("blaze_display_inert", BlazeBurnerDisplay.modelIdFor(HeatLevel.SMOULDERING, blockAbove = false))
        assertEquals("blaze_display_inert", BlazeBurnerDisplay.modelIdFor(HeatLevel.SMOULDERING, blockAbove = true))

        assertEquals("blaze_display_idle", BlazeBurnerDisplay.modelIdFor(HeatLevel.FADING, blockAbove = false))
        assertEquals("blaze_display_idle", BlazeBurnerDisplay.modelIdFor(HeatLevel.FADING, blockAbove = true))

        assertEquals("blaze_display_idle", BlazeBurnerDisplay.modelIdFor(HeatLevel.KINDLED, blockAbove = false))
        assertEquals("blaze_display_active", BlazeBurnerDisplay.modelIdFor(HeatLevel.KINDLED, blockAbove = true))

        assertEquals("blaze_display_super", BlazeBurnerDisplay.modelIdFor(HeatLevel.SEETHING, blockAbove = false))
        assertEquals("blaze_display_super_active", BlazeBurnerDisplay.modelIdFor(HeatLevel.SEETHING, blockAbove = true))
    }

    @Test
    fun `display anchor puts model y=0 on the block bottom`() {
        // 小烈焰人模型几何是 6..14 像素（blaze/idle.json），本来就落在方块内部，
        // 所以锚点取「模型 y=0 平面 ↔ 方块底面」= 0.5，与整方块家具同口径。
        // 不能借用笼子的 0.53125：那是 (8-(-0.5))/16，为笼子包围盒 -0.5 像素的外扩补偿，
        // 用在小烈焰人上会整体高 1 像素。
        assertEquals(0.5f, BlazeBurnerDisplay.WORLD_TRANSLATION_Y)
    }
}
