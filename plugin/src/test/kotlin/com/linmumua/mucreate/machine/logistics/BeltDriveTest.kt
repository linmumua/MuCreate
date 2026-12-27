package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearNetwork
import com.linmumua.mucreate.gear.GearType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 传送带的滚动档位与传动联动回归测试。
 *
 * 锁定的业务结果：
 * - 带面滚动方向必须与带上物品的移动方向一致（否则看着往东滚、东西却往西走）；停转必须静止；
 * - 一条带两端传动杆由皮带连着，必须同速同向（Create 两端 pulley 同速）；
 *   只给一端动力，另一端以及另一条共用传动杆的带也要转。
 *
 * @author linmumua
 */
class BeltDriveTest {

    private val zLine = BeltLine(LPos(0, 64, 0), LPos(0, 64, 3))
    private val zBack = BeltLine(LPos(0, 64, 3), LPos(0, 64, 0))
    private val xLine = BeltLine(LPos(0, 64, 0), LPos(3, 64, 0))

    // ------------------------------------------------------------------ 滚动档位

    @Test
    fun `停转时滚动档位为still 变体名就是部位名`() {
        assertEquals("still", BeltMath.scrollState(zLine, 0.0))
        // still 不加后缀：旧存档里的 start/middle/end 家具无需迁移
        assertEquals("middle", BeltMath.variantOf("middle", "still"))
        assertEquals("end_p2", BeltMath.variantOf("end", "p2"))
    }

    @Test
    fun `滚动方向与物品移动方向一致`() {
        for (line in listOf(zLine, zBack, xLine)) {
            for (rpm in listOf(32.0, -32.0, 64.0, -128.0)) {
                val state = BeltMath.scrollState(line, rpm)
                // 物品沿世界轴移动的符号 × start→end 方向 > 0 ⇔ 物品朝 end 走 ⇔ 档位 p
                val towardEnd = BeltMath.movementSign(line.axis, rpm) * BeltMath.startToEndSign(line) > 0
                assertEquals(if (towardEnd) 'p' else 'n', state[0], "line=$line rpm=$rpm state=$state")
            }
        }
    }

    @Test
    fun `反转只翻方向不改档位`() {
        val fwd = BeltMath.scrollState(zLine, 64.0)
        val back = BeltMath.scrollState(zLine, -64.0)
        assertTrue(fwd[0] != back[0])
        assertEquals(fwd.substring(1), back.substring(1))
    }

    @Test
    fun `转速越快档位越高`() {
        // 档位是几何阶梯（BeltMath.SCROLL_RUNGS），断言「取到的档位像素速度」而不是档位名：
        // 名字会随阶梯细分变化，而 30 RPM = 1 px/tick 这条口径不能变。
        assertEquals(0.5, BeltMath.scrollRungFor(16.0).pxPerTick, 1e-9)
        assertEquals(1.0, BeltMath.scrollRungFor(32.0).pxPerTick, 1e-9)
        assertEquals(2.0, BeltMath.scrollRungFor(64.0).pxPerTick, 1e-9)
        assertEquals(4.0, BeltMath.scrollRungFor(128.0).pxPerTick, 1e-9)
        assertEquals(8.0, BeltMath.scrollRungFor(256.0).pxPerTick, 1e-9)
    }

    // ------------------------------------------------------------------ 传动联动

    @Test
    fun `beltLinks只返回本世界的两端坐标`() {
        val belts = listOf(Belt("w", zLine), Belt("other", xLine))
        val links = BeltMath.beltLinks("w", belts)
        assertEquals(listOf(Triple(0, 64, 0) to Triple(0, 64, 3)), links)
    }

    private fun shaft(x: Int, z: Int, axis: GearAxis) = GearNetwork.Node(x, 64, z, GearType.SHAFT, axis)

    @Test
    fun `只驱动一端 另一端经皮带同速同向`() {
        // 沿 Z 的带：两端传动杆轴向 X；马达贴在 start 端传动杆的 -X 侧
        val motor = GearNetwork.Node(-1, 64, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val a = shaft(0, 0, GearAxis.X)
        val b = shaft(0, 3, GearAxis.X)
        val links = BeltMath.beltLinks("w", listOf(Belt("w", zLine)))

        val without = GearNetwork().solveDetailed(listOf(motor, a, b)).speeds
        assertEquals(0.0, without.getValue(b).rpm, 1e-9, "没有皮带时远端传动杆不该转（这是旧 bug 的现象）")

        val r = GearNetwork().solveDetailed(listOf(motor, a, b), links = links)
        val sa = r.speeds.getValue(a)
        val sb = r.speeds.getValue(b)
        assertTrue(sa.rpm > 0.0)
        assertEquals(sa.rpm, sb.rpm, 1e-9)
        assertEquals(sa.reversed, sb.reversed)
        assertTrue(r.conflicts.isEmpty())
    }

    @Test
    fun `两条带共用中间传动杆时一起转`() {
        val motor = GearNetwork.Node(-1, 64, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val a = shaft(0, 0, GearAxis.X)
        val mid = shaft(0, 3, GearAxis.X)
        val far = shaft(0, 6, GearAxis.X)
        val belts = listOf(
            Belt("w", BeltLine(LPos(0, 64, 0), LPos(0, 64, 3))),
            Belt("w", BeltLine(LPos(0, 64, 3), LPos(0, 64, 6))),
        )
        val r = GearNetwork().solveDetailed(listOf(motor, a, mid, far), links = BeltMath.beltLinks("w", belts))
        val ra = r.speeds.getValue(a)
        val rf = r.speeds.getValue(far)
        assertTrue(rf.rpm > 0.0, "第二条带的远端也要被带动")
        assertEquals(ra.rpm, rf.rpm, 1e-9)
        assertEquals(ra.reversed, rf.reversed)
    }

    @Test
    fun `端点没有节点的连边被忽略`() {
        val motor = GearNetwork.Node(-1, 64, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val a = shaft(0, 0, GearAxis.X)
        val r = GearNetwork().solveDetailed(listOf(motor, a), links = BeltMath.beltLinks("w", listOf(Belt("w", zLine))))
        assertEquals(2, r.speeds.size)
        assertTrue(r.conflicts.isEmpty())
    }
}
