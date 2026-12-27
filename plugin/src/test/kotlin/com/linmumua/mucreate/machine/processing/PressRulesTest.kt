package com.linmumua.mucreate.machine.processing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 动力压机下压节奏的单测（逆向自 Create 6.0.10 `PressingBehaviour`）。
 *
 * 业务原因：压机必须在压头触底那一刻出产物、每轮只压一次。
 * 若改回"按配方时长累积进度"，压头动画与出货脱节，一轮里还可能压多次（多产）。
 *
 * @author linmumua
 */
class PressRulesTest {

    @Test
    fun `行程速度按原版 lerp 公式随转速变化、停转为 0`() {
        assertEquals(0, PressRules.runningTickSpeed(0.0))
        // 32 RPM：1 + 32/512*59 = 4.6875 → 4
        assertEquals(4, PressRules.runningTickSpeed(32.0))
        assertEquals(60, PressRules.runningTickSpeed(512.0))
        // 超过 512 RPM 不再加速（原版 clamp 到 1）
        assertEquals(60, PressRules.runningTickSpeed(1024.0))
        // 反转同样工作：方向不影响压制
        assertEquals(4, PressRules.runningTickSpeed(-32.0))
    }

    @Test
    fun `触底时刻与整轮时长对齐原版 120 与 240`() {
        // 32 RPM：120/4 = 30 tick 触底；runningTicks > 240 才结束 → 61 tick
        assertEquals(30, PressRules.ticksToPress(32.0))
        assertEquals(61, PressRules.ticksPerCycle(32.0))
        assertNull(PressRules.ticksToPress(0.0))
        assertNull(PressRules.ticksPerCycle(0.0))
    }

    @Test
    fun `一轮行程只在跨过触底那一步出产物一次`() {
        // 32 RPM、每步 10 tick：0→10→20→30(触底)→40→50→60→(结束)
        var elapsed: Int? = null
        var presses = 0
        var steps = 0
        do {
            val s = PressRules.advance(elapsed, 10, 32.0)
            if (s.pressedNow) {
                presses++
                assertEquals(3, steps + 1, "应在第 3 步（30 tick）触底")
            }
            elapsed = s.elapsed
            steps++
        } while (elapsed != null && steps < 100)
        assertEquals(1, presses, "一轮只能压一次，否则多产")
        assertEquals(7, steps, "61 tick 的行程按 10 tick 一步需 7 步走完")
    }

    @Test
    fun `高转速一个周期内完成整轮、仍只压一次`() {
        val s = PressRules.advance(null, 10, 512.0)
        assertTrue(s.pressedNow)
        assertNull(s.elapsed, "行程已结束，下一周期重新扫描下一件")
    }

    @Test
    fun `停转时行程冻结、不出产物`() {
        val s = PressRules.advance(20, 10, 0.0)
        assertFalse(s.pressedNow)
        assertEquals(20, s.elapsed)
    }

    @Test
    fun `世界掉落物要落地才压、传送带上的不要求落地`() {
        assertFalse(PressRules.isPressable(onGround = false, onBelt = false))
        assertTrue(PressRules.isPressable(onGround = true, onBelt = false))
        assertTrue(PressRules.isPressable(onGround = false, onBelt = true))
    }
}
