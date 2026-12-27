package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.windmill.WindmillRigidBody.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车刚体旋转数学的单测。
 *
 * ## 这些用例到底在保护什么业务
 *
 * 风车是**帆拼成的多格结构**，但展示实体只能一格一个，所以结构被切成 N 片、各用
 * 一个 `MotionDisplay`。如果姿态算错，玩家看到的是"每片帆各转各的、结构散架"——
 * 而那台风车在服务端**转速完全正常**，没有任何报错可查。所以这里钉住三件事：
 *
 * 1. **展示流水线恒等**：`实体位置 + translation + leftRotation·p == C + R(θ)(Bᵢ+p)`。
 *    这条是最关键的 —— 它同时钉住了"用四元数左乘"和"translation 不被旋转"两个口径。
 *    一旦有人把 translation 改放进右乘（`rightRotation`），结构立刻散架，本用例先炸。
 * 2. **刚体不变量**：绕轴距离不变、任意两点间距不变。这两条一旦破了，
 *    说明旋转不再是刚体运动（比如漏了归一化、或把轴向量写成了非单位向量）。
 * 3. **边界角度**：0/30/90/180/360 与手算对齐，360° 必须与 0° 完全一致。
 *
 * @author linmumua
 */
class WindmillRigidBodyTest {

    private val eps = 1e-6

    private fun assertVec(expected: Vec3, actual: Vec3, tol: Double = 1e-6, message: String = "") {
        assertEquals(expected.x, actual.x, tol, "$message x")
        assertEquals(expected.y, actual.y, tol, "$message y")
        assertEquals(expected.z, actual.z, tol, "$message z")
    }

    /**
     * 手算口径（右手定则，与 JOML `Quaternionf.rotationAxis` 一致）：
     * - 绕 Y：`x' = x·cos + z·sin`，`z' = −x·sin + z·cos`
     * - 绕 X：`y' = y·cos − z·sin`，`z' = y·sin + z·cos`
     * - 绕 Z：`x' = x·cos − y·sin`，`y' = x·sin + y·cos`
     */
    private fun handRotate(v: Vec3, axis: GearAxis, deg: Double): Vec3 {
        val r = Math.toRadians(deg)
        val c = cos(r)
        val s = sin(r)
        return when (axis) {
            GearAxis.Y -> Vec3(v.x * c + v.z * s, v.y, -v.x * s + v.z * c)
            GearAxis.X -> Vec3(v.x, v.y * c - v.z * s, v.y * s + v.z * c)
            GearAxis.Z -> Vec3(v.x * c - v.y * s, v.x * s + v.y * c, v.z)
        }
    }

    @Test
    fun `0 度时平移为零且旋转是单位四元数`() {
        val base = Vec3(2.0, 1.0, -3.0)
        val t = WindmillRigidBody.translation(base, GearAxis.Y, 0.0)
        assertEquals(0f, t.x, 1e-7f)
        assertEquals(0f, t.y, 1e-7f)
        assertEquals(0f, t.z, 1e-7f)

        val q = WindmillRigidBody.leftRotation(GearAxis.Y, 0.0)
        assertTrue(abs(abs(q.w) - 1f) < 1e-6f, "0° 的四元数虚部应为 0：$q")
        assertTrue(abs(q.x) < 1e-6f && abs(q.y) < 1e-6f && abs(q.z) < 1e-6f)
    }

    @Test
    fun `30 度与手算对齐`() {
        val base = Vec3(4.0, 0.0, 0.0)
        val expected = handRotate(base, GearAxis.Y, 30.0) - base
        assertVec(expected, rotateOf(base, GearAxis.Y, 30.0), 1e-6)
        // 手算直给一次，避免"两边用同一个错误公式"
        assertEquals(4.0 * cos(Math.toRadians(30.0)) - 4.0, expected.x, 1e-12)
        assertEquals(-4.0 * sin(Math.toRadians(30.0)), expected.z, 1e-12)
    }

    @Test
    fun `90 度三个轴向都与手算对齐`() {
        // 绕 Y：(2,0,0) → (0,0,-2)，平移 = (-2,0,-2)
        assertVec(Vec3(-2.0, 0.0, -2.0), rotateOf(Vec3(2.0, 0.0, 0.0), GearAxis.Y, 90.0), 1e-6, "Y90")
        // 绕 X：(0,1,0) → (0,0,1)，平移 = (0,-1,1)
        assertVec(Vec3(0.0, -1.0, 1.0), rotateOf(Vec3(0.0, 1.0, 0.0), GearAxis.X, 90.0), 1e-6, "X90")
        // 绕 Z：(1,0,0) → (0,1,0)，平移 = (-1,1,0)
        assertVec(Vec3(-1.0, 1.0, 0.0), rotateOf(Vec3(1.0, 0.0, 0.0), GearAxis.Z, 90.0), 1e-6, "Z90")
    }

    @Test
    fun `180 度是纯反向平移`() {
        val base = Vec3(2.0, 3.0, -5.0)
        // 180° 绕任意轴：R·B = −B（B 的垂直分量反向，平行分量不变；这里取垂直分量）
        val perp = Vec3(2.0, 0.0, -5.0)
        assertVec(Vec3(-4.0, 0.0, 10.0), rotateOf(perp, GearAxis.Y, 180.0), 1e-6)
        // 平行分量在 180° 下不变 ⇒ 平移沿轴的成分为 0
        assertEquals(0.0, rotateOf(base, GearAxis.Y, 180.0).y, 1e-6)
    }

    @Test
    fun `360 度与 0 度完全一致`() {
        val base = Vec3(3.0, 2.0, 1.0)
        val t0 = WindmillRigidBody.translation(base, GearAxis.Z, 0.0)
        val t360 = WindmillRigidBody.translation(base, GearAxis.Z, 360.0)
        assertEquals(t0.x, t360.x, 1e-6f)
        assertEquals(t0.y, t360.y, 1e-6f)
        assertEquals(t0.z, t360.z, 1e-6f)
        // 归一化后 360 = 0，不累积成 360 这种大数
        assertEquals(0.0, WindmillRigidBody.normalizeDegrees(360.0), 1e-12)
        assertEquals(0.0, WindmillRigidBody.normalizeDegrees(-720.0), 1e-12)
        assertEquals(45.0, WindmillRigidBody.normalizeDegrees(405.0), 1e-12)
    }

    @Test
    fun `展示流水线与刚体旋转恒等`() {
        // 结构：4 片帆，轴心 C，轴 Y
        val c = Vec3(10.0, 64.0, -3.0)
        val axis = GearAxis.Y
        val bases = listOf(
            Vec3(2.0, 0.0, 0.0), Vec3(0.0, 0.0, 2.0),
            Vec3(-2.0, 0.0, 0.0), Vec3(0.0, 0.0, -2.0),
        )
        // 每片帆取几个局部模型点（含离开帆面的点，验证 3D 也成立）
        val localPoints = listOf(
            Vec3(0.0, 0.0, 0.0), Vec3(0.5, 0.5, 0.0), Vec3(-0.5, 0.25, 0.125),
        )
        for (deg in listOf(0.0, 30.0, 90.0, 137.5, 180.0, 270.0, 359.0)) {
            val poses = WindmillRigidBody.poses(bases, axis, deg)
            assertEquals(bases.size, poses.size)
            for ((i, base) in bases.withIndex()) {
                // 实体位置固定：Eᵢ = C + Bᵢ
                val entityPos = c + base
                for (p in localPoints) {
                    val viaDisplay = WindmillRigidBody.worldPointOf(entityPos, poses[i], p)
                    val rigid = c + WindmillRigidBody.rotate(base + p, axis, deg)
                    assertVec(rigid, viaDisplay, 1e-4, "θ=$deg 第 $i 片 点 $p")
                }
            }
        }
    }

    @Test
    fun `全套帆共享同一个 leftRotation`() {
        val bases = listOf(Vec3(1.0, 0.0, 0.0), Vec3(-1.0, 0.0, 0.0), Vec3(0.0, 3.0, 0.0))
        val poses = WindmillRigidBody.poses(bases, GearAxis.X, 47.0)
        val first = poses.first().leftRotation
        for (p in poses) {
            assertEquals(first.x, p.leftRotation.x, 1e-7f, "所有帆必须共享同一个左乘旋转")
            assertEquals(first.y, p.leftRotation.y, 1e-7f)
            assertEquals(first.z, p.leftRotation.z, 1e-7f)
            assertEquals(first.w, p.leftRotation.w, 1e-7f)
        }
    }

    @Test
    fun `绕轴距离在任何角度下都不变`() {
        val pivot = Vec3(0.0, 70.0, 0.0)
        for (axis in GearAxis.entries) {
            val points = listOf(
                Vec3(3.0, 71.0, -2.0), Vec3(-1.5, 69.0, 4.25), Vec3(0.0, 70.0, 0.0),
            )
            for (pt in points) {
                val d0 = distanceToAxis(pt, pivot, axis)
                for (deg in listOf(0.0, 30.0, 90.0, 180.0, 275.5, 360.0)) {
                    val moved = WindmillRigidBody.rotateAbout(pt, pivot, axis, deg)
                    assertEquals(d0, distanceToAxis(moved, pivot, axis), 1e-9, "轴 $axis θ=$deg")
                }
            }
        }
    }

    @Test
    fun `刚体旋转保持任意两点间距`() {
        val c = Vec3(-5.0, 80.0, 12.0)
        val axis = GearAxis.Z
        val bases = listOf(
            Vec3(2.0, 2.0, 0.0), Vec3(-2.0, 2.0, 0.0),
            Vec3(-2.0, -2.0, 0.0), Vec3(2.0, -2.0, 0.0),
        )
        val localPoints = listOf(Vec3(0.0, 0.0, 0.0), Vec3(0.25, -0.25, 0.5))

        // 收集 θ=0 时的所有世界点，作为间距基准
        val flat = ArrayList<Vec3>()
        for (b in bases) for (p in localPoints) flat += c + b + p
        val baseline = ArrayList<Double>()
        for (i in flat.indices) for (j in i + 1 until flat.size) baseline += flat[i].distanceTo(flat[j])

        for (deg in listOf(30.0, 90.0, 180.0, 300.0)) {
            val moved = ArrayList<Vec3>()
            for (b in bases) for (p in localPoints) {
                moved += c + WindmillRigidBody.rotate(b + p, axis, deg)
            }
            var k = 0
            for (i in moved.indices) for (j in i + 1 until moved.size) {
                assertEquals(baseline[k], moved[i].distanceTo(moved[j]), 1e-9, "θ=$deg 第 $k 对点")
                k++
            }
        }
    }

    @Test
    fun `帆在轴上时平移为零`() {
        // 基点落在轴上（沿轴方向的偏移不需要绕行）⇒ 平移恒为 0
        val base = Vec3(0.0, 0.0, 0.0)
        for (axis in GearAxis.entries) {
            for (deg in listOf(0.0, 45.0, 90.0, 180.0)) {
                val t = WindmillRigidBody.translation(base, axis, deg)
                assertEquals(0f, t.length(), 1e-6f, "轴 $axis θ=$deg 时轴上基点的平移应为 0")
            }
        }
        // 沿轴方向的偏移分量同样不产生平移（只有垂直分量转）
        val onAxis = Vec3(0.0, 5.0, 0.0)
        assertEquals(0f, WindmillRigidBody.translation(onAxis, GearAxis.Y, 73.0).length(), 1e-6f)
    }

    /** 点到「过 [pivot]、方向为 [axis]」的直线距离。 */
    private fun distanceToAxis(pt: Vec3, pivot: Vec3, axis: GearAxis): Double {
        val a = WindmillRigidBody.axisVector(axis)
        val d = pt - pivot
        val parallel = a * d.dot(a)
        return (d - parallel).length()
    }

    /** 便捷：把 translation 视为旋转后的位移向量返回。 */
    private fun rotateOf(base: Vec3, axis: GearAxis, deg: Double): Vec3 {
        val t = WindmillRigidBody.translation(base, axis, deg)
        return Vec3(t.x.toDouble(), t.y.toDouble(), t.z.toDouble())
    }
}
