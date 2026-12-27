package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 传送带方向与原版 Create 6.0.10 一致的回归测试。
 *
 * 用户报的 bug：同一传动轴转向，东西走向与南北走向的带移动方向相反。根因是带读到的转速符号是
 * clip 播放方向（乘过 clipDirectionSign，X 轴传动杆为 -1），不是世界转向。
 *
 * 原版参考（反编译 BeltBlockEntity）：
 * - `getMovementFacing`：`(speed < 0) xor (axis == X)` → 负向，否则正向；
 * - `getDirectionalSpeed`：`speed × facing.step × (axis == X ? -1 : 1)`，> 0 表示沿 HORIZONTAL_FACING 走；
 * - HORIZONTAL_FACING = 首 → 尾方向（BeltConnectorItem 按两端差取最近方向）。
 *
 * @author linmumua
 */
class BeltDirectionTest {

    private enum class Facing(val dx: Int, val dz: Int) { NORTH(0, -1), SOUTH(0, 1), WEST(-1, 0), EAST(1, 0) }

    private fun beltAxis(f: Facing) = if (f.dx != 0) GearAxis.X else GearAxis.Z

    /** 带走向为 X 时传动杆沿 Z，反之沿 X。 */
    private fun shaftClip(f: Facing) = GearType.clipFor(if (f.dx != 0) GearAxis.Z else GearAxis.X)

    /** 原版 getMovementFacing 的世界方向 (dx, dz)。 */
    private fun createMovementFacing(f: Facing, speed: Double): Pair<Int, Int> {
        val negative = (speed < 0) xor (beltAxis(f) == GearAxis.X)
        val s = if (negative) -1 else 1
        return if (beltAxis(f) == GearAxis.X) s to 0 else 0 to s
    }

    /** 原版 getDirectionalSpeed 的符号：+1 沿 facing（首→尾），-1 逆 facing。 */
    private fun createDirectionalSign(f: Facing, speed: Double): Int {
        var offset = f.dx + f.dz
        if (beltAxis(f) == GearAxis.X) offset = -offset
        return Math.signum(speed * offset).toInt()
    }

    private fun line(f: Facing, len: Int = 3) = BeltLine(LPos(0, 64, 0), LPos(f.dx * len, 64, f.dz * len))

    @Test
    fun `四朝向正反转 物品方向与原版一致`() {
        for (f in Facing.entries) for (worldRpm in listOf(32.0, -32.0, 128.0, -128.0)) {
            // 模拟 TrackerRegistry：appliedMultiplier 符号 = 世界符号 × clipDirectionSign
            val clip = shaftClip(f)
            val clipSigned = worldRpm * GearKinematics.clipDirectionSign(clip, GearType.SHAFT)
            val rpm = BeltMath.worldSignedRpm(clipSigned, clip, GearType.SHAFT)
            assertEquals(worldRpm, rpm, "还原世界转速 f=$f")

            val l = line(f)
            val sign = BeltMath.movementSign(l.axis, rpm)
            val (mx, mz) = createMovementFacing(f, worldRpm)
            val ours = if (l.axis == GearAxis.X) sign to 0 else 0 to sign
            assertEquals(mx to mz, ours, "世界方向 f=$f rpm=$worldRpm")

            // 带上坐标（首→尾）推进方向 = 原版 getDirectionalSpeed 符号
            val along = sign * BeltMath.startToEndSign(l)
            assertEquals(createDirectionalSign(f, worldRpm), along, "首尾方向 f=$f rpm=$worldRpm")

            // 滚动贴图：p = 朝尾，与物品一致
            assertEquals(if (along > 0) 'p' else 'n', BeltMath.scrollState(l, rpm)[0], "滚动 f=$f rpm=$worldRpm")

            // 实体推送：沿带分量与物品同号
            val m = BeltEntityMotion.movement(l.axis, rpm, BeltMath.SURFACE_Y, 0.0, false, false)!!
            val push = if (l.axis == GearAxis.X) m.first else m.second
            assertEquals(sign.toDouble(), Math.signum(push), "实体 f=$f rpm=$worldRpm")
        }
    }

    @Test
    fun `首尾互换 世界方向不变 带上方向与滚动档位翻转`() {
        for (f in Facing.entries) for (rpm in listOf(64.0, -64.0)) {
            val a = line(f)
            val b = BeltLine(a.end, a.start)
            assertEquals(BeltMath.movementSign(a.axis, rpm), BeltMath.movementSign(b.axis, rpm), "f=$f")
            assertEquals(-BeltMath.startToEndSign(a), BeltMath.startToEndSign(b))
            assertEquals(BeltMath.scrollState(a, rpm).substring(1), BeltMath.scrollState(b, rpm).substring(1))
            assert(BeltMath.scrollState(a, rpm)[0] != BeltMath.scrollState(b, rpm)[0]) { "f=$f rpm=$rpm" }
        }
    }

    @Test
    fun `同一世界转向 X轴与Z轴传动杆的clip符号不再污染方向`() {
        // 修复前直接用 clip 符号：X 轴传动杆（南北带）方向与世界转向相反
        val clipX = GearType.clipFor(GearAxis.X)
        assertEquals(-1, GearKinematics.clipDirectionSign(clipX, GearType.SHAFT))
        assertEquals(64.0, BeltMath.worldSignedRpm(-64.0, clipX, GearType.SHAFT))
        val clipZ = GearType.clipFor(GearAxis.Z)
        assertEquals(64.0, BeltMath.worldSignedRpm(64.0, clipZ, GearType.SHAFT))
    }
}
