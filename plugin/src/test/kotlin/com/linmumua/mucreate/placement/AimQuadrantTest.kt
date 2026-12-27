package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.placement.AimQuadrant.Corner
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [AimQuadrant] 的回归测试。
 *
 * 钉住四件最容易"看着差不多、实际指向错角"的事：
 * 1. **3 个轴 × 4 个角 = 12 种组合**的象限与偏移必须逐一正确（且偏移必须真的是
 *    [GearKinematics.largeSmallMeshOffsets] 里的那一格）；
 * 2. **中轴柱**内的命中点一律"不需要提示"，并与 `PlacementHelper.hitOnShaft` 同口径
 *    （含命中点正好落在格边界时的小数回绕）；
 * 3. **边界并列**（命中点在正中线 / 正好格心）有确定结果；
 * 4. **与 [PlacementHelper] 的斜向助手完全一致**：对大量 du/dv 组合直接调
 *    `PlacementHelper.resolve`，断言落点就是本对象给出的偏移。
 *
 * 所有命中点都通过 [hitPoint] 由「格心 + 平面内偏移」构造，并且**刻意让沿自转轴的分量
 * 偏离 0.5**：如果实现误读了自转轴那一维，测试会变红。
 *
 * @author linmumua
 */
class AimQuadrantTest {

    /** 只回答"这一格是什么传动件"的假世界，其余格默认可替换。 */
    private class FakeCells {
        private val cells = HashMap<Triple<Int, Int, Int>, PlacementHelper.Cell>()

        fun gear(x: Int, y: Int, z: Int, type: GearType, axis: GearAxis) {
            cells[Triple(x, y, z)] = PlacementHelper.Cell(
                ceId = type.id,
                gear = PlacementRules.Placed(type, axis),
                replaceable = false,
            )
        }

        val at: (Int, Int, Int) -> PlacementHelper.Cell = { x, y, z ->
            cells[Triple(x, y, z)] ?: PlacementHelper.Cell()
        }
    }

    /**
     * 由「格心 + 平面内两轴偏移」构造命中点。
     *
     * @param du 沿 u 轴（[AimQuadrant.planeAxes] 的第一根）相对格心的偏移
     * @param dv 沿 v 轴相对格心的偏移
     */
    private fun hitPoint(
        cell: Triple<Int, Int, Int>,
        axis: GearAxis,
        du: Double,
        dv: Double,
    ): Triple<Double, Double, Double> {
        val p = doubleArrayOf(cell.first + 0.5, cell.second + 0.5, cell.third + 0.5)
        val (u, v) = AimQuadrant.planeAxes(axis)
        p[index(u)] += du
        p[index(v)] += dv
        // 沿自转轴的分量给一个与 0.5 无关的值：平面判定不该看它
        p[index(axis)] += AXIS_BIAS
        return Triple(p[0], p[1], p[2])
    }

    private fun index(axis: GearAxis): Int = when (axis) {
        GearAxis.X -> 0
        GearAxis.Y -> 1
        GearAxis.Z -> 2
    }

    /** 一条「轴 + 角 + 平面内偏移 → 期望斜位」的用例。 */
    private data class Case(
        val axis: GearAxis,
        val corner: Corner,
        val du: Double,
        val dv: Double,
        val offset: Triple<Int, Int, Int>,
    )

    /** 12 条用例的 du/dv 各不相同且非对称（都至少有一个分量超出中轴柱的半宽 0.1875）。 */
    private val cases: List<Case> = listOf(
        // axis = X：u = Y（上/下），v = Z（南/北）
        Case(GearAxis.X, Corner.NORTH_EAST, 0.42, -0.17, Triple(0, 1, -1)),
        Case(GearAxis.X, Corner.NORTH_WEST, -0.31, -0.44, Triple(0, -1, -1)),
        Case(GearAxis.X, Corner.SOUTH_WEST, -0.46, 0.22, Triple(0, -1, 1)),
        Case(GearAxis.X, Corner.SOUTH_EAST, 0.24, 0.38, Triple(0, 1, 1)),
        // axis = Y：u = X（东/西），v = Z（南/北）
        Case(GearAxis.Y, Corner.NORTH_EAST, 0.44, -0.09, Triple(1, 0, -1)),
        Case(GearAxis.Y, Corner.NORTH_WEST, -0.36, -0.41, Triple(-1, 0, -1)),
        Case(GearAxis.Y, Corner.SOUTH_WEST, -0.12, 0.47, Triple(-1, 0, 1)),
        Case(GearAxis.Y, Corner.SOUTH_EAST, 0.28, 0.33, Triple(1, 0, 1)),
        // axis = Z：u = X（东/西），v = Y（上/下）
        Case(GearAxis.Z, Corner.NORTH_EAST, 0.45, -0.21, Triple(1, -1, 0)),
        Case(GearAxis.Z, Corner.NORTH_WEST, -0.27, -0.39, Triple(-1, -1, 0)),
        Case(GearAxis.Z, Corner.SOUTH_WEST, -0.18, 0.43, Triple(-1, 1, 0)),
        Case(GearAxis.Z, Corner.SOUTH_EAST, 0.35, 0.26, Triple(1, 1, 0)),
    )

    // ---------------------------------------------------------------- 12 种组合

    @Test
    fun `三个轴各自的四个角都解算正确`() {
        val cell = Triple(3, -5, 7) // 故意用非原点、含负数的格子
        for (c in cases) {
            val hit = hitPoint(cell, c.axis, c.du, c.dv)
            val hint = AimQuadrant.hint(c.axis, cell, hit)
            assertEquals(c.corner, hint.corner, "轴 ${c.axis} du=${c.du} dv=${c.dv} 的角算错")
            assertEquals(c.offset, hint.offset, "轴 ${c.axis} 角 ${c.corner} 的斜位偏移算错")
            assertTrue(hint.needed, "轴 ${c.axis} 角 ${c.corner} 不在中轴柱里，应当提示")
        }
        assertEquals(3 * 4, cases.size, "必须覆盖 3 个轴 × 4 个角")
    }

    @Test
    fun `四个角与啮合纯函数的四个斜位一一对应`() {
        for (axis in GearAxis.entries) {
            val mesh = GearKinematics.largeSmallMeshOffsets(axis)
            val mapped = Corner.entries.map { AimQuadrant.offset(axis, it) }
            assertEquals(4, mapped.toSet().size, "轴 $axis：4 个角必须给出 4 个不同偏移")
            assertEquals(mesh.toSet(), mapped.toSet(), "轴 $axis：角→偏移必须正好覆盖啮合斜位集合")
        }
    }

    @Test
    fun `偏移就是落点相对被瞄准格的位移`() {
        val cell = Triple(-2, 9, 4)
        val hit = hitPoint(cell, GearAxis.Y, 0.44, -0.09)
        val hint = AimQuadrant.hint(GearAxis.Y, cell, hit)
        assertEquals(
            Triple(cell.first + 1, cell.second, cell.third - 1),
            add(cell, hint.offset),
            "落点 = 被瞄准格 + 偏移",
        )
    }

    // ---------------------------------------------------------------- 中轴柱

    @Test
    fun `命中中轴柱内时不提示`() {
        val cell = Triple(0, 0, 0)
        // 格心（正中）与柱内任意一点都不该提示
        assertFalse(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.5, 0.5, 0.5)).needed, "格心在柱内")
        assertFalse(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.4, 0.5, 0.6)).needed, "柱内的偏心点")
        // 柱底 0.3125 到柱顶 0.6875 都在柱内（带 0.001 容差）
        assertFalse(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.3125, 0.5, 0.6875)).needed, "柱的边界仍算柱内")
        assertFalse(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.312, 0.5, 0.5)).needed, "0.312 ≥ 0.3125 − 0.001，仍在容差内")
        assertTrue(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.31, 0.5, 0.5)).needed, "0.31 已越过容差下界 0.3115，算柱外")
    }

    @Test
    fun `命中中轴柱外时需要提示`() {
        val cell = Triple(0, 0, 0)
        assertTrue(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.9, 0.5, 0.5)).needed, "偏出柱外")
        assertTrue(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.5, 0.5, 0.1)).needed, "另一根平面轴偏出柱外")
        // 只有一根轴在柱内、另一根偏出，仍然算"柱外"
        assertTrue(AimQuadrant.hint(GearAxis.Y, cell, Triple(0.5, 0.5, 0.29)).needed, "两根都必须在柱内才算柱内")
    }

    @Test
    fun `中轴柱只用垂直于轴的两根分量判定`() {
        val cell = Triple(0, 0, 0)
        // axis = X 时只看 (y, z)：x 取任何值都不影响
        assertFalse(AimQuadrant.hint(GearAxis.X, cell, Triple(0.0, 0.5, 0.5)).needed)
        assertFalse(AimQuadrant.hint(GearAxis.X, cell, Triple(1.0, 0.5, 0.5)).needed)
        assertTrue(AimQuadrant.hint(GearAxis.X, cell, Triple(0.5, 0.9, 0.5)).needed)
        // axis = Z 时只看 (x, y)
        assertFalse(AimQuadrant.hint(GearAxis.Z, cell, Triple(0.5, 0.5, 0.0)).needed)
        assertTrue(AimQuadrant.hint(GearAxis.Z, cell, Triple(0.5, 0.1, 0.5)).needed)
    }

    @Test
    fun `命中点正好落在格边界时按小数部分回绕（与 PlacementHelper 同口径）`() {
        // hitX = x + 1.0 时格内小数回绕成 0.0 → 落在柱外（这是 hitOnShaft 的真实行为）
        assertTrue(AimQuadrant.hint(GearAxis.Y, Triple(0, 0, 0), Triple(1.0, 0.5, 0.5)).needed)
        assertFalse(AimQuadrant.onShaft(GearAxis.Y, Triple(0, 0, 0), Triple(1.0, 0.5, 0.5)), "回绕成 0.0 → 柱外")
    }

    // ---------------------------------------------------------------- 边界并列

    @Test
    fun `命中正中线时符号按固定规则兜底`() {
        val cell = Triple(0, 0, 0)
        // dv == 0（落在 u 轴中线上）：v 分量取 −1
        val onUAxis = AimQuadrant.hint(GearAxis.Y, cell, Triple(0.9, 0.5, 0.5))
        assertEquals(Corner.NORTH_EAST, onUAxis.corner)
        assertEquals(Triple(1, 0, -1), onUAxis.offset)

        // du == 0（落在 v 轴中线上）：u 分量取 −1
        val onVAxis = AimQuadrant.hint(GearAxis.Y, cell, Triple(0.5, 0.5, 0.9))
        assertEquals(Corner.SOUTH_WEST, onVAxis.corner)
        assertEquals(Triple(-1, 0, 1), onVAxis.offset)

        // 同一条中线的反方向：u 分量仍取 −1
        val onVNegative = AimQuadrant.hint(GearAxis.Y, cell, Triple(0.5, 0.5, 0.1))
        assertEquals(Corner.NORTH_WEST, onVNegative.corner)
        assertEquals(Triple(-1, 0, -1), onVNegative.offset)

        // 另两个轴的代表：中线兜底与轴无关（都是 −1）
        assertEquals(Triple(0, 1, -1), AimQuadrant.hint(GearAxis.X, cell, Triple(0.5, 0.9, 0.5)).offset)
        assertEquals(Triple(1, -1, 0), AimQuadrant.hint(GearAxis.Z, cell, Triple(0.9, 0.5, 0.5)).offset)
    }

    @Test
    fun `两个平面偏移都是零时逐轴给出固定兜底象限`() {
        val cell = Triple(0, 0, 0)
        val center = Triple(0.5, 0.5, 0.5)

        // 格心必在中轴柱里：一定不提示
        val x = AimQuadrant.hint(GearAxis.X, cell, center)
        assertEquals(Corner.SOUTH_WEST, x.corner)
        assertEquals(Triple(0, -1, 1), x.offset)

        val y = AimQuadrant.hint(GearAxis.Y, cell, center)
        assertEquals(Corner.NORTH_EAST, y.corner)
        assertEquals(Triple(1, 0, -1), y.offset)

        val z = AimQuadrant.hint(GearAxis.Z, cell, center)
        assertEquals(Corner.NORTH_EAST, z.corner)
        assertEquals(Triple(1, -1, 0), z.offset)

        for (h in listOf(x, y, z)) assertFalse(h.needed, "格心命中不该提示")
    }

    // ---------------------------------------------------------------- 负方向 / 非整数

    @Test
    fun `负方块坐标与负方向命中点`() {
        val cell = Triple(-8, -3, -5)
        // axis = X，偏下（−Y）、偏北（−Z）→ 西北角
        val hint = AimQuadrant.hint(GearAxis.X, cell, Triple(-7.19, -2.94, -4.87))
        assertEquals(Corner.NORTH_WEST, hint.corner)
        assertEquals(Triple(0, -1, -1), hint.offset)
        assertEquals(Triple(-8, -4, -6), add(cell, hint.offset))
        assertTrue(hint.needed, "|du| = 0.44 明显在柱外")
    }

    @Test
    fun `非整数非对称命中点读的是命中点而不是格心`() {
        val cell = Triple(12, -7, 3)
        // du = +0.44、dv = +0.06：两轴偏移量差得很远，且都是正的 → 东南角
        val hit = Triple(12.94, -6.19, 3.56)
        val hint = AimQuadrant.hint(GearAxis.Y, cell, hit)
        assertEquals(Corner.SOUTH_EAST, hint.corner)
        assertEquals(Triple(1, 0, 1), hint.offset)
        assertEquals(Triple(13, -7, 4), add(cell, hint.offset))

        // 同一格、同样的轴，只把命中点换成格心：结果必须不同（格心走兜底象限）
        val atCenter = AimQuadrant.hint(GearAxis.Y, cell, Triple(12.5, -6.5, 3.5))
        assertEquals(Corner.NORTH_EAST, atCenter.corner)
        assertNotEquals(
            hint.offset,
            atCenter.offset,
            "若两者相同，说明实现根本没读 hitX/hitY/hitZ",
        )

        // 只翻转 v 分量的符号，象限必须跟着翻
        val mirrored = AimQuadrant.hint(GearAxis.Y, cell, Triple(12.94, -6.19, 3.44))
        assertEquals(Corner.NORTH_EAST, mirrored.corner)
        assertEquals(Triple(1, 0, -1), mirrored.offset)
    }

    // ---------------------------------------------------------------- 与 PlacementHelper 一致性

    @Test
    fun `与 PlacementHelper 的斜向助手逐格一致`() {
        // 覆盖：四个角、正中线（0.0）、格边界（±0.5）、绝对值相等的并列、以及上下不对称的值
        val grid = listOf(-0.5, -0.37, -0.11, 0.0, 0.05, 0.29, 0.5)
        var checked = 0
        var diagonalHits = 0
        for (axis in GearAxis.entries) {
            val cell = Triple(0, 0, 0)
            for (du in grid) for (dv in grid) {
                val hit = hitPoint(cell, axis, du, dv)
                val hint = AimQuadrant.hint(axis, cell, hit)

                val cells = FakeCells()
                // 被点的是大齿轮 → 手持小齿轮走 DiagonalCogHelper 那条分支
                cells.gear(0, 0, 0, GearType.LARGE, axis)
                val target = PlacementHelper.resolve(
                    heldCeId = "cogwheel",
                    aim = PlacementHelper.Aim(
                        0, 0, 0, BlockFace.UP,
                        hitX = hit.first, hitY = hit.second, hitZ = hit.third,
                    ),
                    playerFacing = BlockFace.NORTH,
                    cellAt = cells.at,
                )

                val label = "axis=$axis du=$du dv=$dv"
                if (!hint.needed) {
                    // 在柱内：助手让位，不该出现斜向规则
                    assertTrue(
                        target == null || target.rule != PlacementHelper.Rule.DIAGONAL,
                        "$label：柱内不该命中斜向助手",
                    )
                } else {
                    assertNotNull(target, "$label：柱外应当有落点")
                    assertEquals(PlacementHelper.Rule.DIAGONAL, target.rule, "$label：应当命中斜向助手")
                    assertEquals(
                        hint.offset,
                        Triple(target.x, target.y, target.z),
                        "$label：本对象给出的偏移与放置助手选中的斜位不一致",
                    )
                    diagonalHits++
                }
                checked++
            }
        }

        assertEquals(3 * 7 * 7, checked, "3 个轴 × 7×7 个命中偏移都要比过")
        assertTrue(diagonalHits > 100, "绝大多数组合应当真的走到斜向助手分支（实际 $diagonalHits）")
    }

    /** [cell] + [offset]。 */
    private fun add(cell: Triple<Int, Int, Int>, offset: Triple<Int, Int, Int>): Triple<Int, Int, Int> =
        Triple(cell.first + offset.first, cell.second + offset.second, cell.third + offset.third)

    private companion object {
        /** 沿自转轴的分量偏移：只用于证明"这一维不参与平面判定"。 */
        const val AXIS_BIAS = 0.31
    }
}
