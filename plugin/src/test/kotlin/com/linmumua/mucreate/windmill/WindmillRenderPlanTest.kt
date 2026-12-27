package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.windmill.WindmillRigidBody.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车分片渲染方案的纯逻辑单测。
 *
 * ## 这些用例保护什么业务
 *
 * 玩家要看到的是"**整台风车绕轴承转**"，而不是"每片帆各自转一下"。数学恒等式已经在
 * `WindmillRigidBodyTest` 里钉住了；本文件钉的是**驱动层那几项一旦写错就会毁掉观感的决定**：
 *
 * 1. **实体位置必须等于 `C + Bᵢ`**：恒等式的全部前提。有人为了"跟手"去挪实体位置，
 *    结构就散了 —— 而且服务端转速、报错一切正常，线上才看得出来。
 * 2. **viewRange 必须按外接球统一给**：按单片给的话，远处看风车会缺外圈。
 * 3. **插值必须是 1 tick**：大于 1 时平移走弦、旋转走弧，离轴心远的帆错位更大。
 * 4. **RPM → 角度**：16 RPM = 4.8°/tick，写错一个数量级就是"转得像陀螺"或"根本不转"。
 *
 * @author linmumua
 */
class WindmillRenderPlanTest {

    private fun close(a: Double, b: Double, eps: Double = 1e-9) = abs(a - b) < eps

    /** 一片帆的摆位：实体位置必须恰好是 `C + Bᵢ`，且 Bᵢ = 方块中心 − 轴心。 */
    @Test
    fun `placements put entity at center plus base`() {
        val center = Vec3(10.5, 64.5, 10.5)
        val cells = listOf(
            WindmillStructure.Pos(10, 64, 10),
            WindmillStructure.Pos(13, 64, 10),
            WindmillStructure.Pos(10, 67, 10),
        )
        val placements = WindmillRenderPlan.placements(center, cells)
        assertEquals(3, placements.size)
        for (p in placements) {
            // 实体位置 = C + Bᵢ（恒等式前提，逐字校验）
            assertTrue(close(p.position.x, center.x + p.base.x))
            assertTrue(close(p.position.y, center.y + p.base.y))
            assertTrue(close(p.position.z, center.z + p.base.z))
            // 方块中心口径
            assertTrue(close(p.position.x, p.cell.x + 0.5))
            assertTrue(close(p.position.y, p.cell.y + 0.5))
            assertTrue(close(p.position.z, p.cell.z + 0.5))
        }
    }

    /**
     * 最关键的一条：把摆位 + 姿态代进展示流水线，世界点必须**精确**落在刚体旋转的位置。
     *
     * 这条同时钉住"实体位置恒定"与"translation 不被旋转"两个口径 ——
     * 任何一处被改坏，相邻帆就不再共享同一个 θ，线上表现为结构散架。
     */
    @Test
    fun `sail world points follow rigid rotation about center`() {
        val center = Vec3(0.5, 64.5, 0.5)
        val cells = listOf(
            WindmillStructure.Pos(0, 64, 0),
            WindmillStructure.Pos(4, 64, 0),
            WindmillStructure.Pos(0, 68, 0),
        )
        val placements = WindmillRenderPlan.placements(center, cells)
        for (degrees in listOf(0.0, 17.0, 90.0, 180.0, 271.5)) {
            val poses = WindmillRenderPlan.poses(placements, GearAxis.Z, degrees)
            assertEquals(placements.size, poses.size)
            for (i in placements.indices) {
                val p = placements[i]
                val pose = poses[i]
                // 局部模型原点 p = 0：世界点应当就是 C + R(θ)Bᵢ
                val world = WindmillRigidBody.worldPointOf(p.position, pose, Vec3(0.0, 0.0, 0.0))
                val expected = center + WindmillRigidBody.rotate(p.base, GearAxis.Z, degrees)
                assertTrue(close(world.x, expected.x, 1e-5), "θ=$degrees i=$i x")
                assertTrue(close(world.y, expected.y, 1e-5), "θ=$degrees i=$i y")
                assertTrue(close(world.z, expected.z, 1e-5), "θ=$degrees i=$i z")
            }
        }
    }

    /** 外接球半径 = 最远帆到轴心 + 余量；空结构为 0。 */
    @Test
    fun `bounding radius covers farthest sail`() {
        assertEquals(0.0, WindmillRenderPlan.boundingRadius(emptyList()))
        val bases = listOf(Vec3(0.0, 0.0, 0.0), Vec3(3.0, 4.0, 0.0)) // 最远 5
        assertEquals(
            5.0 + WindmillRenderPlan.BOUNDING_MARGIN_BLOCKS,
            WindmillRenderPlan.boundingRadius(bases),
            1e-9,
        )
    }

    /**
     * viewRange 必须**随结构变大而变大**，否则远处的帆先消失、风车缺一块。
     *
     * 口径：原版 `1.0 = 64 格`，所以半径 0 时 ≈ 32/64 = 0.5，半径 32 时应接近 1.0。
     */
    @Test
    fun `view range grows with structure radius`() {
        val small = WindmillRenderPlan.viewRangeMultiplier(0.0)
        val medium = WindmillRenderPlan.viewRangeMultiplier(16.0)
        val large = WindmillRenderPlan.viewRangeMultiplier(32.0)
        assertTrue(small < medium, "结构变大时 viewRange 必须变大")
        assertTrue(medium < large)
        assertTrue(close(small.toDouble(), 0.5, 1e-6), "半径 0 → 32 格可见 → 0.5")
        assertTrue(close(large.toDouble(), 1.0, 1e-6), "半径 32 → 64 格可见 → 1.0")
        // 上限收敛，不会因超大结构算出荒唐值
        assertTrue(WindmillRenderPlan.viewRangeMultiplier(1000.0) <= WindmillRenderPlan.MAX_VIEW_RANGE_MULTIPLIER)
    }

    /**
     * 插值必须是 1 tick。
     *
     * 大于 1 时，客户端对 translation 与 leftRotation 各自线性插值，而
     * `translation = R(θ)Bᵢ − Bᵢ` 是非线性的 ⇒ 平移走弦、旋转走弧，
     * 且弦高与半径成正比 ⇒ **离轴心远的帆错位更大**，相邻帆之间出现缝。
     * 这条用例把"1 tick"钉成契约，防止有人为了省发包把它调回 3。
     */
    @Test
    fun `interpolation stays at one tick`() {
        assertEquals(1, WindmillRenderPlan.INTERPOLATION_TICKS)
    }

    /** RPM → 度/tick：1 RPM = 0.3°/tick，16 RPM = 4.8°/tick。 */
    @Test
    fun `rpm converts to degrees per tick`() {
        assertTrue(close(WindmillRenderPlan.degreesPerTick(1.0), 0.3))
        assertTrue(close(WindmillRenderPlan.degreesPerTick(16.0), 4.8))
        assertTrue(close(WindmillRenderPlan.degreesPerTick(0.0), 0.0))
    }

    /** 角度取墙钟纯函数：同一 tick 两次取值必须完全相同（同网同步的前提）。 */
    @Test
    fun `degrees come from wall clock drive`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        // 时钟本身只记"参考角"；角速度由 retime 给出（与传动网重算时的口径一致）。
        clock.retime(1.0, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = WindmillRenderPlan.degreesPerTick(16.0), phase = 0.0)
        val a = WindmillRenderPlan.degreesAt(drive, 100.0)
        val b = WindmillRenderPlan.degreesAt(drive, 100.0)
        assertEquals(a, b, "同一 tick 必须给出同一角度，否则同网不同步")
        // 100 tick × 1°/tick（时钟）× 4.8（ratio）= 480°（连续角，不取模）
        assertTrue(close(a, 480.0, 1e-6), "实际 $a")
        // 下一 tick 恰好推进一个 tick 的量
        assertTrue(close(WindmillRenderPlan.degreesAt(drive, 101.0) - a, 4.8, 1e-6))
    }

    /** 帆数 → 转速 → 角度：8 片 1 RPM、64 片 8 RPM、128 片 16 RPM（上限）。 */
    @Test
    fun `sail count drives windmill rpm`() {
        assertEquals(1, WindmillSpeed.rpmOf(8))
        assertEquals(8, WindmillSpeed.rpmOf(64))
        assertEquals(16, WindmillSpeed.rpmOf(128))
        assertEquals(16, WindmillSpeed.rpmOf(1000))
    }
}
