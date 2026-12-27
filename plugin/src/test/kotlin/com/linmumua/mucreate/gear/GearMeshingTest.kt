package com.linmumua.mucreate.gear

import com.linmumua.mucreate.model.RotationDrive
import kotlin.math.abs
import kotlin.test.*

/**
 * 大小齿轮啮合规则与相位的单测（对标 Create 6.0 的 ICogWheel.isLargeToSmallCog）。
 *
 * @author linmumua
 */
class GearMeshingTest {
    // ====================================================== 转速比（对标 Create 6.0 规则 3）
    @Test
    fun `大-小斜向、同轴Y、X±1 Z±1、速度比-2`() {
        val r1 = GearKinematics.ratio(
            GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.Y,
            Triple(1, 0, 1),
        )
        assertEquals(-2.0, r1)
        val r2 = GearKinematics.ratio(
            GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.Y,
            Triple(-1, 0, -1),
        )
        assertEquals(-2.0, r2)
    }

    @Test
    fun `大-小斜向、同轴Z、X±1 Y±1、速度比-2`() {
        val r = GearKinematics.ratio(
            GearType.LARGE, GearAxis.Z, GearType.SMALL, GearAxis.Z,
            Triple(-1, 1, 0),
        )
        assertEquals(-2.0, r)
    }

    @Test
    fun `小-大斜向、同轴X、Y±1 Z±1、速度比-0点5`() {
        val r = GearKinematics.ratio(
            GearType.SMALL, GearAxis.X, GearType.LARGE, GearAxis.X,
            Triple(0, 1, -1),
        )
        assertEquals(-0.5, r)
    }

    @Test
    fun `大-小正交相邻不啮合`() {
        val r = GearKinematics.ratio(
            GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.Y,
            Triple(0, 0, 1),
        )
        assertEquals(0.0, r)
    }

    @Test
    fun `大-小不同轴不啮合`() {
        val r = GearKinematics.ratio(
            GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.X,
            Triple(1, 0, 1),
        )
        assertEquals(0.0, r)
    }

    @Test
    fun `小-小正交相邻仍然-1`() {
        val r = GearKinematics.ratio(
            GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y,
            Triple(1, 0, 0),
        )
        assertEquals(-1.0, r)
    }

    @Test
    fun `小-小斜向不啮合`() {
        val r = GearKinematics.ratio(
            GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y,
            Triple(1, 0, 1),
        )
        assertEquals(0.0, r)
    }

    // ====================================================== 相位（Create 6.0 rotationOffset + shouldOffset）
    @Test
    fun `小齿轮坐标和偶返回22点5、奇返回0`() {
        val ph0 = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 0, 0, 0)
        val ph1 = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 1, 0, 0)
        assertEquals(22.5, ph0)
        assertEquals(0.0, ph1)
    }

    @Test
    fun `大齿轮坐标和偶返回22点5、奇返回11点25`() {
        val ph0 = RotationDrive.meshPhase(GearType.LARGE, GearAxis.Y, 0, 0, 0)
        val ph1 = RotationDrive.meshPhase(GearType.LARGE, GearAxis.Y, 1, 0, 0)
        assertEquals(22.5, ph0)
        assertEquals(11.25, ph1)
    }

    @Test
    fun `轴向为X时看y+z`() {
        val ph0 = RotationDrive.meshPhase(GearType.SMALL, GearAxis.X, 999, 0, 0)
        val ph1 = RotationDrive.meshPhase(GearType.SMALL, GearAxis.X, 998, 1, 0)
        assertEquals(22.5, ph0)
        assertEquals(0.0, ph1)
    }

    @Test
    fun `齿轮箱不是齿轮、始终返回0`() {
        val ph0 = RotationDrive.meshPhase(GearType.GEARBOX, GearAxis.Y, 0, 0, 0)
        val ph1 = RotationDrive.meshPhase(GearType.GEARBOX, GearAxis.Y, 1, 0, 1)
        assertEquals(0.0, ph0)
        assertEquals(0.0, ph1)
    }

    // ====================================================== 啮合在任意时刻齿不穿插（几何断言）

    private fun teeth(type: GearType) = if (type == GearType.LARGE) 16 else 8

    /** 垂直于轴的平面内两坐标（与 RotationDrive.inPlaneSum 同一对）。 */
    private fun inPlane(axis: GearAxis, o: Triple<Int, Int, Int>): Pair<Int, Int> = when (axis) {
        GearAxis.Y -> o.first to o.third
        GearAxis.X -> o.second to o.third
        GearAxis.Z -> o.first to o.second
    }

    /** x 取模 1 到 [0,1)。 */
    private fun frac(x: Double) = ((x % 1.0) + 1.0) % 1.0

    /**
     * 齿角取模断言：A 在接触方向 α 上的"齿位"（(α-φA)·NA/360 mod 1，0 = 正对齿）
     * 与 B 在反方向 α+180 上的齿位之和必须 ≡ 1/2 —— 即 A 的齿正对 B 的齿间，任何时刻都成立。
     *
     * 角度按 clip 模式的口径直接算：倍率 1 = 9°/tick（spin clip 2 秒一圈），
     * 啮合件按求解器给的 ratio 取角速度、按 [RotationDrive.meshPhase] 取相位。
     * 这里不需要（也不存在）旧的 Clock/Drive 类。
     */
    private fun assertMeshed(
        aType: GearType, bType: GearType, axis: GearAxis,
        aPos: Triple<Int, Int, Int>, offset: Triple<Int, Int, Int>,
    ) {
        val ratio = GearKinematics.ratio(aType, axis, bType, axis, offset)
        assertTrue(ratio != 0.0, "$aType→$bType 偏移 $offset 应啮合")
        val bPos = Triple(aPos.first + offset.first, aPos.second + offset.second, aPos.third + offset.third)
        val aPhase = RotationDrive.meshPhase(aType, axis, aPos.first, aPos.second, aPos.third)
        val bPhase = RotationDrive.meshPhase(bType, axis, bPos.first, bPos.second, bPos.third)
        val (u, v) = inPlane(axis, offset)
        val alpha = Math.toDegrees(Math.atan2(v.toDouble(), u.toDouble()))
        val na = teeth(aType)
        val nb = teeth(bType)
        var t = 0.0
        while (t < 200.0) {
            // 倍率 1 时每 tick 9°；b 的方向与比例由 ratio 表达（负号 = 反向）
            val aAngle = 9.0 * t + aPhase
            val bAngle = 9.0 * ratio * t + bPhase
            val sa = frac((alpha - aAngle) * na / 360.0)
            val sb = frac((alpha + 180.0 - bAngle) * nb / 360.0)
            val err = abs(frac(sa + sb) - 0.5)
            assertTrue(err < 1e-6, "$aType@$aPos ↔ $bType@$bPos t=$t 齿没有交错（误差 $err 齿）")
            t += 0.37
        }
    }

    @Test
    fun `小-小正交相邻 任意时刻齿与齿间互补 三个轴 两种奇偶`() {
        for (axis in GearAxis.entries) {
            for (start in listOf(Triple(0, 0, 0), Triple(1, 0, 0), Triple(3, -2, 5))) {
                for (dir in listOf(Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1))) {
                    val along = when (axis) { GearAxis.X -> dir.first; GearAxis.Y -> dir.second; GearAxis.Z -> dir.third }
                    if (along != 0) continue
                    assertMeshed(GearType.SMALL, GearType.SMALL, axis, start, dir)
                }
            }
        }
    }

    @Test
    fun `大-小斜向相邻 任意时刻齿与齿间互补 三个轴 四个斜向 双向`() {
        for (axis in GearAxis.entries) {
            for (start in listOf(Triple(0, 0, 0), Triple(1, 0, 0), Triple(0, 1, 1), Triple(-3, 4, 7))) {
                for (offset in GearKinematics.largeSmallMeshOffsets(axis)) {
                    assertMeshed(GearType.LARGE, GearType.SMALL, axis, start, offset)
                    assertMeshed(GearType.SMALL, GearType.LARGE, axis, start, offset)
                }
            }
        }
    }

    @Test
    fun `大小啮合位 正好是同轴平面内的 4 个斜向格`() {
        for (axis in GearAxis.entries) {
            val offsets = GearKinematics.largeSmallMeshOffsets(axis)
            assertEquals(4, offsets.toSet().size)
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                val o = Triple(dx, dy, dz)
                assertEquals(o in offsets, GearKinematics.isLargeToSmallCog(axis, axis, o), "axis=$axis offset=$o")
            }
            // 不同轴永不啮合
            GearAxis.entries.filter { it != axis }.forEach { other ->
                offsets.forEach { assertFalse(GearKinematics.isLargeToSmallCog(axis, other, it)) }
            }
        }
    }

    @Test
    fun `摆放校验不挡大小斜向啮合位 挡正交穿插位`() {
        for (axis in GearAxis.entries) {
            for (o in GearKinematics.largeSmallMeshOffsets(axis)) {
                // 大齿轮放在小齿轮的斜向格、反过来也一样：都必须放行
                for ((placing, other) in listOf(GearType.LARGE to GearType.SMALL, GearType.SMALL to GearType.LARGE)) {
                    val v = PlacementRules.validate(placing, axis) { dx, dy, dz ->
                        if (Triple(dx, dy, dz) == o) PlacementRules.Placed(other, axis) else null
                    }
                    assertTrue(v.allowed, "$placing 斜向 $o 贴 $other（轴 $axis）应放行：${v.reason}")
                }
            }
        }
        // 正交相邻（不在轴向）：大小互相穿插 → 拒绝
        val bad = PlacementRules.validate(GearType.SMALL, GearAxis.Y) { dx, dy, dz ->
            if (Triple(dx, dy, dz) == Triple(1, 0, 0)) PlacementRules.Placed(GearType.LARGE, GearAxis.Y) else null
        }
        assertFalse(bad.allowed)
    }

    @Test
    fun `旧相位公式会让大小齿轮齿对齿 回归保护`() {
        // 旧实现：大齿轮偶 0 / 奇 11.25，小齿轮偶 0 / 奇 22.5。大(0,0,0)-小(1,0,1)都是偶数 → 0 + 0，
        // 代入 2·oL + oS ≡ 22.5 (mod 45) 不成立。新公式（偶 22.5 / 22.5）成立。
        val oL = RotationDrive.meshPhase(GearType.LARGE, GearAxis.Y, 0, 0, 0)
        val oS = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 1, 0, 1)
        assertEquals(22.5, ((2 * oL + oS) % 45.0 + 45.0) % 45.0, 1e-9)
    }
}
