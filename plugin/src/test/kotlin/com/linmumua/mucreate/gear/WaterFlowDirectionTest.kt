package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 水车"按水流方向决定转向"的回归测试。
 *
 * 这些用例钉住的是**玩家可见的行为**：
 * - 只要轮盘平面内有净流动就**必须转**（两侧同向 → 叠加、不抵消）；
 * - 转向只由**水流方向**决定：水流反向 → 转向反向；同一股水落在轮盘平面内任意位置 → 一致转向；
 * - 两侧等量反向 → 净流为 0 → 停转；非等量反向 → 按净流方向；
 * - 水平轴水车能被**竖直下落水**驱动（下落分量在轮盘平面内，不能被清零）；
 * - 无水 / 静止 / 沿轴灌水 → 不出力（flowScore 0）；
 * - 方向能沿 `Speed.reversed` 符号链传给下游（这才是真正把转向送到两条渲染路径的地方）。
 *
 * 转向符号约定（见 [KineticEnvironment.flowScore] 的 KDoc）：以轴 = X 为例，
 * `+Z` 水流 → −1、`-Z` → +1、`+Y`（上升）→ +1、`-Y`（下落）→ −1。取哪个方向算"正转"只是约定，
 * 上层只关心 `reversed = score < 0` 与"反向 → 反向"。
 *
 * @author linmumua
 */
class WaterFlowDirectionTest {

    // ---------------------------------------------------------------- flowScore 纯函数

    /**
     * 小水车、自转轴 = X（轮盘平面 = Y-Z）。符号约定：+Z→−1、−Z→+1、+Y→+1、−Y→−1。
     * 注意：新算法下符号**只取决于净流方向**，与采样格落在顶/底/前/后无关。
     */
    private fun scoreX(flow: (Triple<Int, Int, Int>) -> Triple<Double, Double, Double>?): Int =
        KineticEnvironment.flowScore(GearType.WATER_WHEEL, GearAxis.X, flow)

    /** 小水车、自转轴 = Z（轮盘平面 = X-Y）。符号约定：+X→+1、−X→−1、+Y→+1、−Y→−1。 */
    private fun scoreZ(flow: (Triple<Int, Int, Int>) -> Triple<Double, Double, Double>?): Int =
        KineticEnvironment.flowScore(GearType.WATER_WHEEL, GearAxis.Z, flow)

    @Test
    fun `单侧水流反向 转向相反`() {
        val plusZ = scoreX { off -> if (off == Triple(0, -1, 0)) Triple(0.0, 0.0, 1.0) else null }
        val minusZ = scoreX { off -> if (off == Triple(0, -1, 0)) Triple(0.0, 0.0, -1.0) else null }
        assertEquals(-1, plusZ)
        assertEquals(+1, minusZ)
        assertEquals(-plusZ, minusZ, "水流反向必须让转向相反")
    }

    @Test
    fun `两侧同向水流 不抵消 仍按水流方向转`() {
        // 顶 + 底 两格都放**同一世界方向**的水流（这是此前"两头都有水就停转"的场景）
        fun both(z: Double): Int = scoreX { off ->
            when (off) {
                Triple(0, 1, 0), Triple(0, -1, 0) -> Triple(0.0, 0.0, z)
                else -> null
            }
        }
        val plusZ = both(1.0)
        val minusZ = both(-1.0)
        assertTrue(plusZ != 0, "两侧同向水流必须转（不能被两侧切向相互抵消为 0）")
        assertEquals(-1, plusZ)
        assertEquals(+1, minusZ)
        assertEquals(-plusZ, minusZ, "水流反向必须让转向相反")

        // 与"单侧同向水流"给出相同方向（转向只由水流方向决定）
        val single = scoreX { off -> if (off == Triple(0, 1, 0)) Triple(0.0, 0.0, 1.0) else null }
        assertEquals(single, plusZ, "两侧同向应与单侧同向给出一致方向")
    }

    @Test
    fun `两侧反向水流 按净流 等量则停转`() {
        // 等量反向：顶 +Z、底 −Z → 净流为 0 → 停转
        val cancel = scoreX { off ->
            when (off) {
                Triple(0, 1, 0) -> Triple(0.0, 0.0, 1.0)
                Triple(0, -1, 0) -> Triple(0.0, 0.0, -1.0)
                else -> null
            }
        }
        assertEquals(0, cancel, "两侧等量反向 → 净流为 0 → 停转")

        // 非等量：顶 +Z 强(2)、底 −Z 弱(1) → 净流指向 +Z → −1
        val netPlusZ = scoreX { off ->
            when (off) {
                Triple(0, 1, 0) -> Triple(0.0, 0.0, 2.0)
                Triple(0, -1, 0) -> Triple(0.0, 0.0, -1.0)
                else -> null
            }
        }
        assertEquals(-1, netPlusZ, "非等量反向按净流方向（+Z）定号")

        // 反过来：顶 +Z 弱(1)、底 −Z 强(2) → 净流指向 −Z → +1
        val netMinusZ = scoreX { off ->
            when (off) {
                Triple(0, 1, 0) -> Triple(0.0, 0.0, 1.0)
                Triple(0, -1, 0) -> Triple(0.0, 0.0, -2.0)
                else -> null
            }
        }
        assertEquals(+1, netMinusZ)
        assertEquals(-netPlusZ, netMinusZ, "净流反向 → 转向相反")
    }

    @Test
    fun `水平轴 竖直下落水 能驱动且反向翻转`() {
        // 轴 X：竖直下落 (0,-1,0) 落在轮盘平面（Y-Z）内，不能被清零 → 必须能驱动
        val fallX = scoreX { off -> if (off == Triple(0, 0, 1)) Triple(0.0, -1.0, 0.0) else null }
        assertTrue(fallX != 0, "水平轴水车应能被竖直下落水驱动")
        val riseX = scoreX { off -> if (off == Triple(0, 0, 1)) Triple(0.0, 1.0, 0.0) else null }
        assertEquals(-fallX, riseX, "下落/上升反向 → 转向相反")

        // 真实水帘：多个轮缘格同时竖直下落，方向与单格一致、非 0
        val fallMany = scoreX { off ->
            when (off) {
                Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1) -> Triple(0.0, -1.0, 0.0)
                else -> null
            }
        }
        assertTrue(fallMany != 0)
        assertEquals(fallX, fallMany, "多格同向竖直下落 → 与单格方向一致")

        // 轴 Z：竖直下落同样在轮盘平面（X-Y）内 → 能驱动（用小水车轮缘格 (1,0,0)）
        val fallZ = scoreZ { off -> if (off == Triple(1, 0, 0)) Triple(0.0, -1.0, 0.0) else null }
        assertTrue(fallZ != 0, "轴 Z 也应能被竖直下落水驱动")
        val riseZ = scoreZ { off -> if (off == Triple(1, 0, 0)) Triple(0.0, 1.0, 0.0) else null }
        assertEquals(-fallZ, riseZ)
    }

    @Test
    fun `同一水流方向 不同轮缘位置给一致转向`() {
        // 轴 X：同一股 +Z 水流，无论落在顶/底/前/后哪一格，符号一致为 −1
        val cells = listOf(Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1))
        val signs = cells.map { cell -> scoreX { if (it == cell) Triple(0.0, 0.0, 1.0) else null } }
        assertTrue(signs.all { it == -1 }, "同一 +Z 水流在各位置应一致为 -1，实际=$signs")

        // 反向 −Z：各位置一致为 +1
        val revSigns = cells.map { cell -> scoreX { if (it == cell) Triple(0.0, 0.0, -1.0) else null } }
        assertTrue(revSigns.all { it == +1 }, "同一 -Z 水流在各位置应一致为 +1，实际=$revSigns")

        // 轴 Z：同一股 +X 水流，各位置一致为 +1
        val cellsZ = listOf(Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 1, 0), Triple(0, -1, 0))
        val signsZ = cellsZ.map { cell -> scoreZ { if (it == cell) Triple(1.0, 0.0, 0.0) else null } }
        assertTrue(signsZ.all { it == +1 }, "轴 Z 同一 +X 水流各位置应一致为 +1，实际=$signsZ")
    }

    @Test
    fun `无水或静止水 都不出力`() {
        assertEquals(0, scoreX { null }, "无水 → 0")
        assertEquals(0, scoreX { Triple(0.0, 0.0, 0.0) }, "有流体但静止 → 0")
    }

    @Test
    fun `沿自转轴灌入的水不产生扭矩`() {
        // 轴 = X，水流沿 +X（轴向分量被剔除）→ 0
        val score = scoreX { off -> if (off == Triple(0, 1, 0)) Triple(1.0, 0.0, 0.0) else null }
        assertEquals(0, score)
    }

    @Test
    fun `大型水车同样按轮盘平面判定 且电流反向转向相反`() {
        // 轴 = Z 的大水车，只在 (1,1,0) 格给 (−Y) 水流：轮盘平面 X-Y 含 Y，非 0
        val one = Triple(1, 1, 0)
        val forward = KineticEnvironment.flowScore(GearType.LARGE_WATER_WHEEL, GearAxis.Z) { off ->
            if (off == one) Triple(0.0, -1.0, 0.0) else null
        }
        val reversed = KineticEnvironment.flowScore(GearType.LARGE_WATER_WHEEL, GearAxis.Z) { off ->
            if (off == one) Triple(0.0, 1.0, 0.0) else null
        }
        assertTrue(forward != 0)
        assertEquals(-forward, reversed, "大水流反向必须让大型水车转向相反")
    }

    // ---------------------------------------------------------------- 方向沿求解链传递

    private val network = GearNetwork()

    private fun wheel(x: Int, sign: Int, active: Boolean = true) =
        GearNetwork.Node(x, 0, 0, GearType.WATER_WHEEL, GearAxis.X, active = active, waterFlowSign = sign)

    private fun shaft(x: Int) = GearNetwork.Node(x, 0, 0, GearType.SHAFT, GearAxis.X)

    private fun GearNetwork.SolveResult.rpm(n: GearNetwork.Node) = speeds.getValue(n).rpm
    private fun GearNetwork.SolveResult.rev(n: GearNetwork.Node) = speeds.getValue(n).reversed

    @Test
    fun `水车源方向反转时下游逐级反转`() {
        val w = wheel(0, sign = -1)
        val s1 = shaft(1)
        val s2 = shaft(2)
        val r = network.solveDetailed(listOf(w, s1, s2))
        assertEquals(8.0, r.rpm(s1), 1e-9)
        assertTrue(r.rev(w), "源的方向来自 waterFlowSign = -1")
        assertTrue(r.rev(s1), "同轴 +1 不减反")
        assertTrue(r.rev(s2))
    }

    @Test
    fun `水车源正转时下游正转`() {
        val w = wheel(0, sign = +1)
        val s1 = shaft(1)
        val r = network.solveDetailed(listOf(w, s1))
        assertEquals(8.0, r.rpm(s1), 1e-9)
        assertFalse(r.rev(w))
        assertFalse(r.rev(s1))
    }

    @Test
    fun `未指定方向的旧行为 仍是正转`() {
        // waterFlowSign 默认 0（老调用方只给 active=true）→ 正转，保持向后兼容
        val w = wheel(0, sign = 0)
        val s1 = shaft(1)
        val r = network.solveDetailed(listOf(w, s1))
        assertEquals(8.0, r.rpm(s1), 1e-9)
        assertFalse(r.rev(s1))
    }

    @Test
    fun `无水水车停转 下游为0`() {
        val w = wheel(0, sign = -1, active = false)
        val s1 = shaft(1)
        val r = network.solveDetailed(listOf(w, s1))
        assertEquals(0.0, r.rpm(w), 1e-9)
        assertEquals(0.0, r.rpm(s1), 1e-9)
    }
}
