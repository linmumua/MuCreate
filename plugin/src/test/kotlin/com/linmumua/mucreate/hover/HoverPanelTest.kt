package com.linmumua.mucreate.hover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 面板布局的边界条件测试。
 *
 * 为什么值得单测：换边阈值、上下钳制、超窄屏这些分支在游戏里很难稳定复现，
 * 而一旦算错的表现是「面板跑出屏幕」或「在边缘疯狂闪」，靠肉眼很难定位是哪个分支。
 *
 * @author linmumua
 */
class PanelLayoutTest {

    private val W = 1920f
    private val H = 1080f

    @Test
    fun `指针在左侧时面板放右边`() {
        val s = PanelLayout.solve(100f, 500f, 240f, 80f, W, H)
        assertEquals(1, s.side)
        assertEquals(100f + PanelLayout.GAP, s.rect.x)
    }

    @Test
    fun `指针贴近右边缘时换到左侧`() {
        val cursorX = W - 30f
        val s = PanelLayout.solve(cursorX, 500f, 240f, 80f, W, H)
        assertEquals(-1, s.side, "右侧放不下必须换左边")
        assertEquals(cursorX - PanelLayout.GAP - 240f, s.rect.x)
    }

    @Test
    fun `面板始终不越出右边界`() {
        for (cx in 0..1920 step 40) {
            val s = PanelLayout.solve(cx.toFloat(), 500f, 240f, 80f, W, H)
            assertTrue(s.rect.right <= W - PanelLayout.MARGIN + 0.01f, "cx=$cx 越界: ${s.rect}")
        }
    }

    @Test
    fun `面板始终不越出左边界`() {
        for (cx in 0..1920 step 40) {
            val s = PanelLayout.solve(cx.toFloat(), 500f, 240f, 80f, W, H)
            assertTrue(s.rect.x >= PanelLayout.MARGIN - 0.01f, "cx=$cx 越界: ${s.rect}")
        }
    }

    @Test
    fun `指针贴顶部时面板被钳制在留白内`() {
        val s = PanelLayout.solve(400f, 0f, 240f, 80f, W, H)
        assertTrue(s.rect.y >= PanelLayout.MARGIN)
    }

    @Test
    fun `指针贴底部时面板不越出下边界`() {
        val s = PanelLayout.solve(400f, H, 240f, 80f, W, H)
        assertTrue(s.rect.bottom <= H - PanelLayout.MARGIN + 0.01f, "${s.rect}")
    }

    @Test
    fun `内容高于可用高度时标记 clipped`() {
        val s = PanelLayout.solve(400f, 500f, 240f, H * 2, W, H)
        assertTrue(s.clipped)
        assertTrue(s.rect.h <= H - 2 * PanelLayout.MARGIN + 0.01f)
    }

    @Test
    fun `内容宽于可用宽度时钳到可用宽度`() {
        val s = PanelLayout.solve(400f, 500f, W * 2, 80f, W, H)
        assertTrue(s.rect.w <= W - 2 * PanelLayout.MARGIN + 0.01f)
    }

    @Test
    fun `迟滞：已在左侧且左侧仍放得下时保持左侧`() {
        // 指针右移一点，右侧其实已经放得下，但上一帧在左侧 -> 应保持左侧，避免抖动
        val cursorX = W - 400f
        val first = PanelLayout.solve(cursorX, 500f, 240f, 80f, W, H)
        val second = PanelLayout.solve(cursorX, 500f, 240f, 80f, W, H, previousSide = -1)
        assertEquals(-1, second.side, "上一帧在左侧时不应立刻换回右侧")
        assertTrue(first.rect.w > 0)
    }

    @Test
    fun `shouldFlip 与 solve 的换边判定一致`() {
        val cursorX = W - 30f
        assertTrue(PanelLayout.shouldFlip(cursorX, 240f, W))
        assertEquals(-1, PanelLayout.solve(cursorX, 500f, 240f, 80f, W, H).side)
    }
}

/**
 * 淡入淡出状态机测试。
 *
 * @author linmumua
 */
class HoverAnimatorTest {

    @Test
    fun `初始为隐藏且不可见`() {
        val a = HoverAnimator()
        assertEquals(HoverAnimator.State.HIDDEN, a.state)
        assertFalse(a.visible)
    }

    @Test
    fun `淡入后到达 SHOWN 且 alpha 为 1`() {
        val a = HoverAnimator()
        a.toShown()
        repeat(30) { a.tick(1f / 60f) }
        assertEquals(HoverAnimator.State.SHOWN, a.state)
        assertEquals(1f, a.alpha, 0.001f)
        assertEquals(0f, a.offsetY, 0.001f)
    }

    @Test
    fun `淡出后回到 HIDDEN 且不可见`() {
        val a = HoverAnimator()
        a.toShown()
        repeat(30) { a.tick(1f / 60f) }
        a.toHidden()
        repeat(30) { a.tick(1f / 60f) }
        assertEquals(HoverAnimator.State.HIDDEN, a.state)
        assertFalse(a.visible)
    }

    @Test
    fun `淡入过程中有正向位移`() {
        val a = HoverAnimator()
        a.toShown()
        a.tick(0.01f)
        assertTrue(a.offsetY > 0f, "淡入应自下而上，offsetY 为正")
    }

    @Test
    fun `淡出过程中有向上位移`() {
        val a = HoverAnimator()
        a.toShown()
        repeat(30) { a.tick(1f / 60f) }
        a.toHidden()
        a.tick(0.02f)
        assertTrue(a.offsetY < 0f, "淡出应向上飘，offsetY 为负")
    }

    @Test
    fun `alpha 单调且在 0 到 1 之间`() {
        val a = HoverAnimator()
        a.toShown()
        var prev = 0f
        repeat(20) {
            a.tick(1f / 60f)
            assertTrue(a.alpha >= prev - 1e-6f, "淡入过程 alpha 不应回退")
            assertTrue(a.alpha in 0f..1f)
            prev = a.alpha
        }
    }
}
