package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 创造马达「正 / 反转」符号链路回归（调值 UI 调负值方向不变的根因）。
 *
 * 根因链条：`ValueBoxStore.rpm` 旧实现取 `abs` → 负值被抹平 → `GearNetwork.solveDetailed`
 * 拿到恒正的源转速 → 旋转层永远同向。修复口径：
 * - `ValueBoxStore.rpm` 原样返回**带符号**的存储值；
 * - `solveDetailed` 把源转速的**符号折算进 `Speed.reversed`**、`rpm` 恒取绝对值，
 *   使符号能沿 BFS 的 xor 链传到所有下游与两条渲染路径（appliedMultiplier / Drive）。
 *
 * 这些用例只碰纯求解器（不依赖 Bukkit），业务逻辑一旦把符号丢掉（回到 abs、或直接
 * 保留负 rpm 导致下游被 `multiplierOf` 的 `rpm<=0→0` 判停），都会变红。
 */
class CreativeMotorDirectionTest {

    private fun motor() = GearNetwork.Node(
        0, 0, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0),
    )

    private fun shaft(x: Int) = GearNetwork.Node(x, 0, 0, GearType.SHAFT, GearAxis.X)

    @Test
    fun `负的源转速折成 reversed 且下游同轴继承反向`() {
        val m = motor()
        val s = shaft(1)
        val r = GearNetwork().solveDetailed(listOf(m, s)) { -256.0 }
        // 对外契约：rpm 恒非负，方向只在 reversed 上
        assertEquals(256.0, r.speeds.getValue(m).rpm, 1e-9, "源 rpm 必须取幅值")
        assertTrue(r.speeds.getValue(m).reversed, "负源转速应折成反转")
        assertEquals(256.0, r.speeds.getValue(s).rpm, 1e-9, "同轴下游转速应等于源")
        assertTrue(r.speeds.getValue(s).reversed, "同轴 +1 应继承源的反转")
    }

    @Test
    fun `正的源转速保持正转`() {
        val m = motor()
        val s = shaft(1)
        val r = GearNetwork().solveDetailed(listOf(m, s)) { 256.0 }
        assertEquals(256.0, r.speeds.getValue(m).rpm, 1e-9)
        assertFalse(r.speeds.getValue(m).reversed)
        assertFalse(r.speeds.getValue(s).reversed)
    }

    @Test
    fun `负源经一次啮合后方向翻回正向`() {
        // 马达(轴 X) — 小齿轮1(轴 X，同轴 +1) — 小齿轮2(轴 X，正交 -1 啮合)
        val m = motor()
        val small1 = GearNetwork.Node(1, 0, 0, GearType.SMALL, GearAxis.X)
        val small2 = GearNetwork.Node(1, 0, 1, GearType.SMALL, GearAxis.X) // 与 small1 在 Z 向正交相邻
        val r = GearNetwork().solveDetailed(listOf(m, small1, small2)) { -256.0 }
        assertEquals(256.0, r.speeds.getValue(small1).rpm, 1e-9)
        assertTrue(r.speeds.getValue(small1).reversed, "同轴直连应继承源的反转")
        assertEquals(256.0, r.speeds.getValue(small2).rpm, 1e-9)
        assertFalse(r.speeds.getValue(small2).reversed, "一次 -1 啮合应把反向翻回正向")
    }
}
