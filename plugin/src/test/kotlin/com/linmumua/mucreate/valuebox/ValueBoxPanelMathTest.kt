package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 调值面板纯函数 [ValueBoxPanelMath] 的单测。
 *
 * 钉住三件「改坏就会在游戏里看起来明显错」的事：
 * - 数值 → 拖动条位置（负左正右、两端对齐、无 0 空洞）；
 * - 反向（取负并钳回 ±256）；
 * - 三个按钮的命中矩形（点得到、不串）。
 */
class ValueBoxPanelMathTest {

    // ---------------------------------------------------------------- 数值 → 拖动条

    @Test
    fun `拖动条位置：两端 0 与 1，负值在左正值在右`() {
        assertEquals(0.0, ValueBoxPanelMath.barFraction(-256), 1e-9)
        assertEquals(1.0, ValueBoxPanelMath.barFraction(256), 1e-9)
        // 0 被 clamp 成 +1 → (1+256)/512，落在正中略右
        assertEquals(257.0 / 512.0, ValueBoxPanelMath.barFraction(0), 1e-9)
        assertTrue(ValueBoxPanelMath.barFraction(-100) < 0.5)
        assertTrue(ValueBoxPanelMath.barFraction(100) > 0.5)
    }

    @Test
    fun `拖动条位置随数值单调不减`() {
        var last = -1.0
        for (v in -256..256) {
            if (v == 0) continue
            val f = ValueBoxPanelMath.barFraction(v)
            assertTrue(f >= last - 1e-12, "v=$v f=$f last=$last")
            last = f
        }
    }

    @Test
    fun `游标下标：两端贴边，中间居中`() {
        assertEquals(0, ValueBoxPanelMath.knobIndex(-256))
        assertEquals(ValueBoxPanelMath.BAR_CELLS - 1, ValueBoxPanelMath.knobIndex(256))
        val center = (ValueBoxPanelMath.BAR_CELLS - 1) / 2
        assertEquals(center, ValueBoxPanelMath.knobIndex(1))
    }

    @Test
    fun `拖动条文本长度固定、游标位置正确`() {
        val cells = ValueBoxPanelMath.BAR_CELLS
        // 两侧各一个方括号 → 长度 cells + 2
        assertEquals(cells + 2, ValueBoxPanelMath.barText(123).length)
        // 最大值游标在最后一个格子（索引 cells-1 → 方括号前的字符）
        assertEquals('|', ValueBoxPanelMath.barText(256)[cells])
        // 最小值游标在第一个格子
        assertEquals('|', ValueBoxPanelMath.barText(-256)[1])
        // 只有一个游标
        assertEquals(1, ValueBoxPanelMath.barText(100).count { it == '|' })
    }

    // ---------------------------------------------------------------- 反向 / 文本

    @Test
    fun `反向：取负并钳在合法区间`() {
        assertEquals(-16, ValueBoxPanelMath.reverse(16))
        assertEquals(16, ValueBoxPanelMath.reverse(-16))
        assertEquals(-256, ValueBoxPanelMath.reverse(256))
        assertEquals(256, ValueBoxPanelMath.reverse(-256))
        // 0 被 clamp 成 +1，反向得 -1
        assertEquals(-1, ValueBoxPanelMath.reverse(0))
    }

    @Test
    fun `大字数值带正负号与 RPM`() {
        assertEquals("+16 RPM", ValueBoxPanelMath.signedText(16))
        assertEquals("-256 RPM", ValueBoxPanelMath.signedText(-256))
        assertEquals("+1 RPM", ValueBoxPanelMath.signedText(0)) // 0 钳成 +1
    }

    @Test
    fun `方向文案：正顺时针负逆时针`() {
        assertEquals("顺时针", ValueBoxPanelMath.directionText(1))
        assertEquals("逆时针", ValueBoxPanelMath.directionText(-1))
    }

    @Test
    fun `机器显示名`() {
        assertEquals("创造马达", ValueBoxPanelMath.machineName(Machine.CREATIVE_MOTOR))
        assertEquals("调速器", ValueBoxPanelMath.machineName(Machine.SPEED_CONTROLLER))
    }

    // ---------------------------------------------------------------- 布局 / 按钮命中

    @Test
    fun `三个按钮各点各中、空白处不中`() {
        val layout = ValueBoxPanelMath.layout(360.0, 240.0)
        val byButton = layout.buttons.associateBy { it.button }

        val confirm = byButton.getValue(ValueBoxPanelMath.Button.CONFIRM).rect
        val reverse = byButton.getValue(ValueBoxPanelMath.Button.REVERSE).rect
        val close = byButton.getValue(ValueBoxPanelMath.Button.CLOSE).rect

        assertEquals(ValueBoxPanelMath.Button.CONFIRM, layout.hit(confirm.cx, confirm.cy))
        assertEquals(ValueBoxPanelMath.Button.REVERSE, layout.hit(reverse.cx, reverse.cy))
        assertEquals(ValueBoxPanelMath.Button.CLOSE, layout.hit(close.cx, close.cy))
        // 面板中心（数值/拖动条区域）不命中任何按钮
        assertNull(layout.hit(0.0, 0.0))
    }

    @Test
    fun `按钮矩形互不重叠且都在画布范围内`() {
        val layout = ValueBoxPanelMath.layout(360.0, 240.0)
        val rects = layout.buttons.map { it.rect }
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                val a = rects[i]
                val b = rects[j]
                val overlapX = kotlin.math.abs(a.cx - b.cx) < (a.halfW + b.halfW)
                val overlapY = kotlin.math.abs(a.cy - b.cy) < (a.halfH + b.halfH)
                assertTrue(!(overlapX && overlapY), "按钮 $i 与 $j 重叠")
            }
        }
        // 最右边的关闭按钮（含半宽）不越界（画布宽 360 → 右边界 180）
        val close = layout.buttons.first { it.button == ValueBoxPanelMath.Button.CLOSE }.rect
        assertTrue(close.cx + close.halfW <= 180.0)
    }

    // ---------------------------------------------------------------- 幂等：重建决策

    @Test
    fun `未构建时首次返回 BUILD`() {
        assertEquals(
            ValueBoxPanelMath.PanelAction.BUILD,
            ValueBoxPanelMath.decidePanelAction(false, 0.0, 0.0, 360.0, 240.0),
        )
    }

    @Test
    fun `已构建且画布尺寸一致时只更新不重建`() {
        // 修复「点一下跳出很多面板」的关键：同尺寸刷新绝不能返回 BUILD/REBUILD
        val action = ValueBoxPanelMath.decidePanelAction(true, 360.0, 240.0, 360.0, 240.0)
        assertEquals(ValueBoxPanelMath.PanelAction.UPDATE_ONLY, action)
        // 反复相同尺寸都稳定为 UPDATE_ONLY（不会因多次 onSurfaceChanged 累积重建）
        repeat(50) {
            assertEquals(
                ValueBoxPanelMath.PanelAction.UPDATE_ONLY,
                ValueBoxPanelMath.decidePanelAction(true, 320.0, 180.0, 320.0, 180.0),
            )
        }
    }

    @Test
    fun `已构建但画布尺寸变化时才允许重建一次`() {
        assertEquals(
            ValueBoxPanelMath.PanelAction.REBUILD,
            ValueBoxPanelMath.decidePanelAction(true, 360.0, 240.0, 320.0, 180.0),
        )
        assertEquals(
            ValueBoxPanelMath.PanelAction.REBUILD,
            ValueBoxPanelMath.decidePanelAction(true, 320.0, 180.0, 320.0, 181.0),
        )
    }

    @Test
    fun `sameSurface 容差内相等、超出则不相等`() {
        assertTrue(ValueBoxPanelMath.sameSurface(320.0, 180.0, 320.0, 180.0))
        assertTrue(ValueBoxPanelMath.sameSurface(320.0, 180.0, 320.0 + 1e-9, 180.0 - 1e-9))
        assertTrue(!ValueBoxPanelMath.sameSurface(320.0, 180.0, 320.5, 180.0))
    }
}
