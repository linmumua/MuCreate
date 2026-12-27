package com.linmumua.mucreate.machine.processing

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 压头位移单测（逆向自 Create 6.0.10 `PressingBehaviour.getRenderedHeadOffset` / `MechanicalPressRenderer`）。
 *
 * 业务原因：压头必须在出产物那一刻（runningTicks=120）正好触底、空闲停在顶部；
 * 若位移曲线与 [PressRules.PRESS_AT] 错开，玩家会看到"没压到就出了铁板"。
 *
 * @author linmumua
 */
class PressHeadMathTest {

    @Test
    fun `原版曲线 0 在顶部、120 触底、160 后匀速抬回、240 回顶`() {
        assertEquals(0.0, PressHeadMath.renderedHeadOffset(0.0), 1e-9)
        assertEquals(1.0, PressHeadMath.renderedHeadOffset(PressRules.PRESS_AT.toDouble()), 1e-9)
        // 60：(60/240*2)^3 = 0.125，加速下压
        assertEquals(0.125, PressHeadMath.renderedHeadOffset(60.0), 1e-9)
        // 200：(240-200)/240*3 = 0.5
        assertEquals(0.5, PressHeadMath.renderedHeadOffset(200.0), 1e-9)
        assertEquals(0.0, PressHeadMath.renderedHeadOffset(240.0), 1e-9)
    }

    @Test
    fun `触底时刻与出产物时刻一致`() {
        val rpm = 32.0
        val toPress = PressRules.ticksToPress(rpm)!!
        val speed = PressRules.runningTickSpeed(rpm)
        // 出产物的那个 tick，压头已压到底（行程 ≥120 且 <160 为满位移）
        assertTrue(toPress * speed in 120 until 160)
        assertEquals(1.0, PressHeadMath.headDropBlocks(toPress.toDouble(), rpm, PressHeadMath.WORLD_OFFSET), 1e-9)
        assertEquals(1.1875, PressHeadMath.headDropBlocks(toPress.toDouble(), rpm, PressHeadMath.BELT_OFFSET), 1e-9)
    }

    @Test
    fun `空闲、停转、走完一轮都停在顶部`() {
        assertEquals(0.0, PressHeadMath.headDropBlocks(0.0, 32.0, 1.0))
        assertEquals(0.0, PressHeadMath.headDropBlocks(30.0, 0.0, 1.0))
        assertTrue(PressHeadMath.isStrokeOver(30.0, 0.0))
        val cycle = PressRules.ticksPerCycle(32.0)!!
        assertEquals(0.0, PressHeadMath.headDropBlocks(cycle.toDouble(), 32.0, 1.0))
        assertTrue(PressHeadMath.isStrokeOver(cycle.toDouble(), 32.0))
    }

    /**
     * 按 PressHeadAnimator 的口径模拟一轮：每 2 tick 采样（前视 2 tick），经 needsUpdate 去重后"下发"。
     * 返回 (采样 tick, 目标位移, 是否下发) 序列。
     */
    private fun simulate(rpm: Double, modeOffset: Double): List<Triple<Long, Double, Boolean>> {
        val out = ArrayList<Triple<Long, Double, Boolean>>()
        var entityY = 0f
        var tick = 0L
        while (true) {
            val elapsed = (tick + 2).toDouble()
            val over = PressHeadMath.isStrokeOver(elapsed, rpm)
            val drop = if (over) 0.0 else PressHeadMath.headDropBlocks(elapsed, rpm, modeOffset)
            val send = PressHeadMath.needsUpdate(entityY, drop)
            if (send) entityY = (-drop).toFloat()
            out += Triple(tick, drop, send)
            if (over) break
            tick += 2
        }
        return out
    }

    @Test
    fun `触底停留期间目标单调不减、不再重复下发（根因：重发 delay 让客户端重放上一段补间而抽搐）`() {
        for (rpm in listOf(16.0, 32.0, 64.0, 128.0)) {
            val speed = PressRules.runningTickSpeed(rpm)
            val samples = simulate(rpm, PressHeadMath.BELT_OFFSET)
            // 下压到触底再停留到 160：目标单调不减
            val untilLift = samples.filter { (it.first + 2) * speed < 160 }
            untilLift.zipWithNext().forEach { (a, b) ->
                assertTrue(b.second >= a.second - 1e-9, "rpm=$rpm tick=${b.first} 目标回跳 ${a.second}→${b.second}")
            }
            // 触底平台期：第一次到达满位移下发一次，其后同目标一律不下发
            val plateau = untilLift.filter { abs(it.second - PressHeadMath.BELT_OFFSET) < 1e-9 }
            assertTrue(plateau.isNotEmpty(), "rpm=$rpm 没有触底平台")
            assertTrue(plateau.drop(1).none { it.third }, "rpm=$rpm 触底期间仍在重复下发")
        }
    }

    @Test
    fun `needsUpdate 去重判定`() {
        assertFalse(PressHeadMath.needsUpdate(-1.1875f, 1.1875))
        assertFalse(PressHeadMath.needsUpdate(0f, 0.0))
        assertTrue(PressHeadMath.needsUpdate(-1.0f, 1.1875))
        assertTrue(PressHeadMath.needsUpdate(-1.1875f, 0.0))
        // 一像素 (1/16 格) 的变化必须下发
        assertTrue(PressHeadMath.needsUpdate(0f, 1.0 / 16))
    }

    @Test
    fun `整轮曲线连续：相邻采样差有上界、最终回到顶部`() {
        for (rpm in listOf(16.0, 32.0, 64.0)) {
            val speed = PressRules.runningTickSpeed(rpm)
            val samples = simulate(rpm, PressHeadMath.BELT_OFFSET)
            // 曲线最大斜率：下压段 3·(t/120)²/120 ≤ 0.025/runningTick；每步 2 tick
            val bound = 0.025 * 2 * speed * PressHeadMath.BELT_OFFSET + 1e-6
            samples.dropLast(1).zipWithNext().forEach { (a, b) ->
                assertTrue(abs(b.second - a.second) <= bound, "rpm=$rpm tick=${b.first} 跳变 ${a.second}→${b.second}")
            }
            assertEquals(0.0, samples.last().second, 1e-9)
        }
    }
}
