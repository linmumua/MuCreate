package com.linmumua.mucreate.hover

import com.linmumua.mucreate.placement.AimQuadrant.Corner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * [ActionBarGovernor] 的节流状态机测试。
 *
 * 这个类存在的唯一理由是"不要每 tick 发一次 ActionBar"（全服共享单槽位，抢占式覆盖会把
 * 其它插件的提示全挤掉）。所以这里逐条钉住三条规则，并且**每条都对应一个会变红的改法**：
 *
 * | 测试 | 改坏哪一行会变红 |
 * |---|---|
 * | [首次显示发一次] | `step` 里 `if (next == null)` / `next != shown` 分支的返回值 |
 * | [内容不变不发] | 把 `next != shown` 改成恒真，或删掉提前返回的 `Step.Idle` |
 * | [换角或换目标要重发] | 把 `ScreenPointer.Hud` 的 `corner` / `gearX` 从 data class 里去掉 |
 * | [每 20 tick 保活一次] | `keepAliveTicks` 的比较符号（`>=` ↔ `>`）或删掉 `shownAtTick` 更新 |
 * | [隐藏只发一次清空] | 把 `shown = null` 之后的提前返回删掉（变成每 tick 发空包） |
 * | [forget 后相同内容会重发] | `forget()` 里漏掉 `shown = null` |
 *
 * @author linmumua
 */
class ActionBarGovernorTest {

    /** 一份默认内容；测试只按需改其中一两个字段。 */
    private fun hud(
        world: String = "world",
        gearX: Int = 10,
        corner: Corner = Corner.NORTH_EAST,
        arrow: ScreenPointer.Arrow = ScreenPointer.Arrow.UP_RIGHT,
        pixels: Int = 0,
    ): ScreenPointer.Hud = ScreenPointer.Hud(
        world = world,
        gearX = gearX, gearY = 64, gearZ = -20,
        corner = corner,
        arrow = arrow,
        pixels = pixels,
    )

    /** 取一份"要发出去的内容"，断言它是 [ActionBarGovernor.Step.Send] 且内容一致。 */
    private fun assertSends(step: ActionBarGovernor.Step, expected: ScreenPointer.Hud?) {
        val send = assertIs<ActionBarGovernor.Step.Send>(step)
        assertEquals(expected, send.hud)
    }

    @Test
    fun `首次显示发一次`() {
        val governor = ActionBarGovernor()
        val hud = hud()
        assertSends(governor.step(hud, tick = 0), hud)
    }

    /** 连读 500 tick 同一份内容，只有保活那几次会发 —— 也就是"不刷屏"的核心断言。 */
    @Test
    fun `内容不变不发`() {
        val governor = ActionBarGovernor()
        val hud = hud()
        governor.step(hud, tick = 0)
        for (tick in 1L..19L) {
            assertEquals(ActionBarGovernor.Step.Idle, governor.step(hud, tick), "tick = $tick")
        }
    }

    /** 盘面角变了（同一个齿轮）必须立刻重发：玩家看到的是不同码位/不同位置。 */
    @Test
    fun `换角或换目标要重发`() {
        val governor = ActionBarGovernor()
        governor.step(hud(corner = Corner.NORTH_EAST), tick = 0)

        val swung = hud(corner = Corner.SOUTH_WEST)
        assertSends(governor.step(swung, tick = 1), swung)

        // 换成另一颗齿轮（坐标不同）同样要重发
        val other = hud(gearX = 11, corner = Corner.SOUTH_WEST)
        assertSends(governor.step(other, tick = 2), other)

        // 换世界：坐标相同也不算"内容没变"
        val moved = hud(world = "world_nether", gearX = 11, corner = Corner.SOUTH_WEST)
        assertSends(governor.step(moved, tick = 3), moved)

        // 只有像素位移变了（视角转动）也要重发，否则箭头会停在旧位置
        val shifted = hud(world = "world_nether", gearX = 11, corner = Corner.SOUTH_WEST, pixels = 14)
        assertSends(governor.step(shifted, tick = 4), shifted)
    }

    /** 保活：沉默满 [ActionBarGovernor.KEEP_ALIVE_TICKS] tick 才补一次，之后重新计时。 */
    @Test
    fun `每 20 tick 保活一次`() {
        val governor = ActionBarGovernor()
        val hud = hud()
        assertSends(governor.step(hud, tick = 0), hud)

        val keepAlive = ActionBarGovernor.KEEP_ALIVE_TICKS
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(hud, tick = keepAlive - 1))
        assertSends(governor.step(hud, tick = keepAlive), hud)
        // 计时已重置：保活那一刻不算"又沉默了一整轮"
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(hud, tick = keepAlive * 2 - 1))
        assertSends(governor.step(hud, tick = keepAlive * 2), hud)
    }

    /** 隐藏：只发一次空 ActionBar，之后保持沉默（否则就是每 tick 一个空包）。 */
    @Test
    fun `隐藏只发一次清空`() {
        val governor = ActionBarGovernor()
        governor.step(hud(), tick = 0)

        assertSends(governor.step(null, tick = 1), null)
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(null, tick = 2))
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(null, tick = 21))
    }

    /** 从来没显示过时，隐藏请求不应该产生任何发包。 */
    @Test
    fun `未显示时隐藏不发包`() {
        val governor = ActionBarGovernor()
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(null, tick = 0))
    }

    /** forget（换世界 / 死亡）后，相同内容也要重发一次，否则屏幕空白到下次内容变化。 */
    @Test
    fun `forget 后相同内容会重发`() {
        val governor = ActionBarGovernor()
        val hud = hud()
        governor.step(hud, tick = 0)
        assertEquals(ActionBarGovernor.Step.Idle, governor.step(hud, tick = 1))

        governor.forget()
        assertSends(governor.step(hud, tick = 2), hud)
    }
}
