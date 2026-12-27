package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import com.linmumua.mucreate.valuebox.ValueBoxMath.SlotHit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 「准星落在哪里算对准数值槽」的边界测试 —— 2026-11 修「右键机器方块但 aimedSlot=null」的回归网。
 *
 * 起因（服务端日志，22:27 起连续出现 4 次）：
 * ```
 * [valuebox] linmumua 右键了调值机器方块 -14,127,16（type=CREATIVE_MOTOR）但 renderer.aimedSlot=null
 * ```
 * 同一台机器过几秒换个角度又能打开。根因是命中判据只认 Create 的框本体矩形（半宽 [ValueBoxMath.SLOT_HALF]
 * =一面面积的 25%，中心还被显示偏移推离面中心），而框**只在准星压上去时才画** —— 玩家第一次点只能盲点，
 * 约 3/4 的概率什么都不发生。修法：准星落在**有槽的面内**就算对准（压在框上仍然单独标记），
 * 无槽的面照旧不通。
 *
 * 所以这组测试钉两件事：
 * 1. 面内任何位置都必须命中（否则又回到「点机器没反应」）；
 * 2. **无槽的面一个都不能漏**（否则就成了「点哪都打开」）。
 */
class ValueBoxAimTest {

    private val UP = Triple(0, 1, 0)
    private val DOWN = Triple(0, -1, 0)
    private val NORTH = Triple(0, 0, -1)
    private val SOUTH = Triple(0, 0, 1)
    private val EAST = Triple(1, 0, 0)
    private val WEST = Triple(-1, 0, 0)

    // ---------------------------------------------------------------- 面内任意位置都算命中

    @Test
    fun `横放马达侧面 面内四个角与四边中点都算对准`() {
        // 出轴朝东（日志里 clip=spin_x），看南面：这正是 22:42 那几次 null 的机器朝向
        val m = Machine.CREATIVE_MOTOR
        val f = EAST
        val side = SOUTH
        // 修复前这 8 个点里只有中间那一块（半宽 0.25，中心 (7/16, 11/16)）能命中
        val corners = listOf(
            0.02 to 0.02, 0.98 to 0.02, 0.02 to 0.98, 0.98 to 0.98,
            0.5 to 0.02, 0.5 to 0.98, 0.02 to 0.5, 0.98 to 0.5,
        )
        for ((x, y) in corners) {
            val hit = doubleArrayOf(x, y, 1.0 + 0.01) // 命中点略在面外（浮点/display LIFT 口径）
            assertNotNull(
                ValueBoxMath.slotHit(m, f, side, hit),
                "横放马达南面 ($x,$y) 应算对准（整面容错），修复前这里返回 null",
            )
        }
    }

    @Test
    fun `竖放马达侧面 面内任意位置都算对准`() {
        // 日志里 22:27 的机器：clip=spin → 出轴朝上
        val m = Machine.CREATIVE_MOTOR
        for (side in listOf(NORTH, SOUTH, EAST, WEST)) {
            for (y in listOf(0.02, 0.5, 0.98)) {
                for (along in listOf(0.02, 0.5, 0.98)) {
                    // side 的轴分量取面外表面，另一个面内轴取 along
                    val hit = if (side.first == 0) {
                        doubleArrayOf(if (side.third == 0) 0.5 else along, y, 0.5 + side.third * 0.5)
                    } else {
                        doubleArrayOf(0.5 + side.first * 0.5, y, along)
                    }
                    // 面上沿（y = 0.98）在修复前必红：判定窗口只到 0.875（= 0.625 + 0.25）
                    assertNotNull(ValueBoxMath.slotHit(m, UP, side, hit), "竖放马达 side=$side y=$y along=$along 应算对准")
                }
            }
        }
    }

    @Test
    fun `调速器两个有槽面 面内任意位置都算对准`() {
        val m = Machine.SPEED_CONTROLLER
        for (side in listOf(NORTH, SOUTH)) {
            for (y in listOf(0.02, 0.5, 0.98)) {
                for (x in listOf(0.02, 0.5, 0.98)) {
                    val hit = doubleArrayOf(x, y, 0.5 + side.third * 0.5)
                    assertNotNull(ValueBoxMath.slotHit(m, EAST, side, hit), "调速器 side=$side ($x,$y) 应算对准")
                }
            }
        }
    }

    // ---------------------------------------------------------------- 压在框上单独标记（不回归）

    @Test
    fun `压在框本体上报告 BOX 不是 FACE`() {
        // 调速器南面槽中心 (0.5, 0.6875)
        assertEquals(
            SlotHit.BOX,
            ValueBoxMath.slotHit(Machine.SPEED_CONTROLLER, EAST, SOUTH, doubleArrayOf(0.5, 0.6875, 1.0)),
        )
        // 框外、面内
        assertEquals(
            SlotHit.FACE,
            ValueBoxMath.slotHit(Machine.SPEED_CONTROLLER, EAST, SOUTH, doubleArrayOf(0.5, 0.02, 1.0)),
        )
    }

    // ---------------------------------------------------------------- 无槽的面一个都不能漏

    @Test
    fun `马达出轴面不论点哪里都不命中`() {
        val m = Machine.CREATIVE_MOTOR
        // 出轴朝东：东西两面是轴轴线，Create isSideActive 排除；整面容错绝不能把它们带上
        for (side in listOf(EAST, WEST)) {
            for (y in listOf(0.02, 0.5, 0.98)) {
                for (z in listOf(0.02, 0.5, 0.98)) {
                    val hit = doubleArrayOf(0.5 + side.first * 0.5, y, z)
                    assertNull(ValueBoxMath.slotHit(m, EAST, side, hit), "出轴面 side=$side ($y,$z) 不该命中")
                }
            }
        }
    }

    @Test
    fun `横放马达底面不命中 竖放马达脚座面不命中`() {
        val m = Machine.CREATIVE_MOTOR
        // 横放（出轴水平）：原版 isSideActive 排除 DOWN
        assertNull(ValueBoxMath.slotHit(m, EAST, DOWN, doubleArrayOf(0.5, 0.01, 0.5)))
        // 竖放（出轴朝上）：外壳脚座（黑色横纹那面）落在 casingYaw=0 的南面 → 该面无槽，另外三面有
        val foot = Triple(0, 0, 1)
        assertFalse(ValueBoxMath.sideActive(m, UP, SOUTH, foot))
        assertNull(
            ValueBoxMath.slotHit(m, UP, SOUTH, doubleArrayOf(0.5, 0.5, 0.99), null, foot),
            "脚座面没有槽：整面容错不能把它带上",
        )
        for (side in listOf(NORTH, EAST, WEST)) {
            assertTrue(ValueBoxMath.sideActive(m, UP, side, foot), "side=$side 应有槽")
            assertNotNull(ValueBoxMath.slotHit(m, UP, side, doubleArrayOf(0.5, 0.5, 0.5), null, foot), "side=$side")
        }
    }

    @Test
    fun `调速器上下两面不命中`() {
        val m = Machine.SPEED_CONTROLLER
        assertNull(ValueBoxMath.slotHit(m, EAST, UP, doubleArrayOf(0.5, 0.99, 0.5)))
        assertNull(ValueBoxMath.slotHit(m, EAST, DOWN, doubleArrayOf(0.5, 0.01, 0.5)))
    }

    // ---------------------------------------------------------------- 「点哪一面就是哪一面」（不给所有槽）

    @Test
    fun `不同面命中的槽中心不同 不会点哪都同一个槽`() {
        // 调速器：南面与北面的槽中心 z 不同（一个 15.5/16、一个 0.5/16），说明判定仍按面区分
        val sc = ValueBoxMath.slotCenter(Machine.SPEED_CONTROLLER, EAST, SOUTH)!!
        val nc = ValueBoxMath.slotCenter(Machine.SPEED_CONTROLLER, EAST, NORTH)!!
        assertEquals(15.5 / 16, sc[2], 1e-9)
        assertEquals(0.5 / 16, nc[2], 1e-9)

        // 马达横放：顶面与南面的槽中心不同（顶面没有 +3px 横放侧面上移、也没有 -facing 面内位移）
        val top = ValueBoxMath.slotCenter(Machine.CREATIVE_MOTOR, EAST, UP)!!
        val south = ValueBoxMath.slotCenter(Machine.CREATIVE_MOTOR, EAST, SOUTH)!!
        assertFalse(top.contentEquals(south))
    }

    // ---------------------------------------------------------------- 退化情形（射线/法线）

    @Test
    fun `眼睛在方块内部 射线从背面射出时不算命中`() {
        // 反法线命中：命中点在南面，但视线朝南（dot>0）—— 只有站在方块内部往外看才会这样
        val m = Machine.CREATIVE_MOTOR
        assertNull(
            ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(0.5, 0.5, 1.0), doubleArrayOf(0.0, 0.0, 1.0)),
            "出射面（反法线）不能算对准，否则会在玩家看不见的那一面弹框",
        )
        // 同一命中点、视线正常朝北看进来 → 命中（(0.5,0.5) 正落在框本体上）
        assertEquals(
            SlotHit.BOX,
            ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(0.5, 0.5, 1.0), doubleArrayOf(0.0, 0.0, -1.0)),
        )
    }

    @Test
    fun `射线与面平行时不命中`() {
        val m = Machine.CREATIVE_MOTOR
        // 视线与南面平行（沿 X），dot=0 → 掠射，不能算对准这一面
        assertNull(ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(0.5, 0.5, 1.0), doubleArrayOf(1.0, 0.0, 0.0)))
    }

    @Test
    fun `命中点跑到面外不算命中`() {
        val m = Machine.CREATIVE_MOTOR
        // 面内坐标超出 [0,1]（例如射线其实打在相邻面）不能靠容错蒙过去
        assertNull(ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(1.2, 0.5, 1.0)))
        assertNull(ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(0.5, -0.2, 1.0)))
        // 浮点误差范围内仍应命中（面边缘的命中点常带 1e-7 级外溢）
        assertNotNull(ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(1.0 + 1e-7, 0.5, 1.0)))
    }

    @Test
    fun `法线方向的深度不参与命中判定`() {
        val m = Machine.CREATIVE_MOTOR
        // 命中点可以贴在外表面（本项目整格碰撞），也可以在外表面外一点点（display LIFT）
        for (z in listOf(0.97, 1.0, 1.01)) {
            assertNotNull(ValueBoxMath.slotHit(m, EAST, SOUTH, doubleArrayOf(0.5, 0.3, z)), "z=$z")
        }
    }
}
