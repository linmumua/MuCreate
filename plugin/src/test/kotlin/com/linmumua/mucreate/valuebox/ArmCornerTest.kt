package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import com.linmumua.mucreate.valuebox.ValueBoxRenderer.CornerTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 机械臂四角贴图的回归网 —— 2026-11 修「图1 机械臂前方只有细蓝框、没有马达那种白色四角」。
 *
 * 背景：创造马达（[Machine.CREATIVE_MOTOR]）准星一指就画出 `create:valuebox` 的四角字形 + 数值，
 * 而机械臂根本不在数值框的机器表里，于是它身上什么都不画（截图里看到的细蓝框是
 * `ArmPointFeature` 的取放点预选框，另一条链）。本轮把机械臂接进**同一套四角渲染**，
 * 但按用户要求「只四角、不要文字」。
 *
 * 数据来自 create-1.21.1-6.0.10.jar 反编译 `ArmBlockEntity$SelectionModeValueBox`：
 * - `super((state, direction) -> !direction.getAxis().isVertical())` → 只有**水平四面**有框；
 * - `getLocalOffset = voxel(8, CEILING ? 13 : 3, 15.5)` 再绕 Y 转到当前面；
 * - 本项目机械臂只有地面形态（`carriers.yml` 不带 properties），故恒取 3px。
 *
 * 所以这组测试钉四件事：
 * 1. **支持面**：水平四面都有角标、上下两面一个都不能有；
 * 2. **位置**：贴在底座铜板（0..6px）正面中线，四向对称；
 * 3. **没有文字**：机械臂框里的数值恒为 null（马达那套数值不受影响）；
 * 4. **回收**：同一格同一面必须判等（否则每 tick 重建实体 = 残影 + 发包暴涨）。
 */
class ArmCornerTest {

    private val UP = Triple(0, 1, 0)
    private val DOWN = Triple(0, -1, 0)
    private val NORTH = Triple(0, 0, -1)
    private val SOUTH = Triple(0, 0, 1)
    private val EAST = Triple(1, 0, 0)
    private val WEST = Triple(-1, 0, 0)

    private val horizontal = listOf(NORTH, SOUTH, EAST, WEST)

    // ---------------------------------------------------------------- 支持面

    @Test
    fun `机械臂只有水平四面有角标 上下两面没有`() {
        for (side in horizontal) {
            assertNotNull(ValueBoxMath.armCornerCenter(side), "side=$side 应有四角")
        }
        // 原版 shouldRender 只放水平方向；顶/底画上去就是凭空多出来的框
        assertNull(ValueBoxMath.armCornerCenter(UP))
        assertNull(ValueBoxMath.armCornerCenter(DOWN))
        // 非单位向量不该被当成面（法线分量必须为 0）
        assertNull(ValueBoxMath.armCornerCenter(Triple(0, 0, 0)))
    }

    // ---------------------------------------------------------------- 位置

    @Test
    fun `机械臂四角贴在底座正面中线 高度 3px`() {
        // voxel(8, 3, 15.5) 绕 Y 转到各面：法线轴贴外表面（1 或 0），另一水平轴居中（0.5）
        val y = ValueBoxMath.ARM_BOX_Y_PX / 16.0
        assertEquals(3.0 / 16.0, y, 1e-9)

        val south = ValueBoxMath.armCornerCenter(SOUTH)!!
        assertEquals(0.5, south[0], 1e-9)
        assertEquals(y, south[1], 1e-9)
        assertEquals(1.0, south[2], 1e-9)

        val north = ValueBoxMath.armCornerCenter(NORTH)!!
        assertEquals(0.5, north[0], 1e-9)
        assertEquals(y, north[1], 1e-9)
        assertEquals(0.0, north[2], 1e-9)

        val east = ValueBoxMath.armCornerCenter(EAST)!!
        assertEquals(1.0, east[0], 1e-9)
        assertEquals(y, east[1], 1e-9)
        assertEquals(0.5, east[2], 1e-9)

        val west = ValueBoxMath.armCornerCenter(WEST)!!
        assertEquals(0.0, west[0], 1e-9)
        assertEquals(y, west[1], 1e-9)
        assertEquals(0.5, west[2], 1e-9)
    }

    @Test
    fun `机械臂四向角标完全对称 只换法线轴`() {
        // 用户要求「四向一致」：四个面画出来必须同高、同尺寸、只转朝向 —— 这里钉住几何部分
        val centers = horizontal.associateWith { ValueBoxMath.armCornerCenter(it)!! }
        val heights = centers.values.map { it[1] }.distinct()
        assertEquals(1, heights.size, "四个面的角标必须同高：$heights")
        for (side in horizontal) {
            val c = centers.getValue(side)
            // 面内两条轴：法线轴贴面（0 或 1），另一条居中
            val inPlane = if (side.first != 0) c[2] else c[0]
            assertEquals(0.5, inPlane, 1e-9, "side=$side 的角标必须在另一条水平轴上居中")
            val normal = if (side.first != 0) c[0] else c[2]
            assertEquals(
                if (side.first + side.third > 0) 1.0 else 0.0, normal, 1e-9,
                "side=$side 必须贴在外表面",
            )
        }
    }

    // ---------------------------------------------------------------- 视线方向

    @Test
    fun `机械臂角标只能从外面看`() {
        // 站在南边往北看南面：视线 -Z，法线 +Z → 从外面
        assertTrue(ValueBoxMath.facesViewer(SOUTH, doubleArrayOf(0.0, 0.0, -1.0)))
        // 眼睛在方块里、命中的是出射面：视线 +Z 与法线同向 → 不算
        assertFalse(ValueBoxMath.facesViewer(SOUTH, doubleArrayOf(0.0, 0.0, 1.0)))
        // 平行掠过（视线与法线垂直）也不算对准这个面
        assertFalse(ValueBoxMath.facesViewer(SOUTH, doubleArrayOf(1.0, 0.0, 0.0)))
        for (side in horizontal) {
            val inward = doubleArrayOf(-side.first.toDouble(), 0.0, -side.third.toDouble())
            assertTrue(ValueBoxMath.facesViewer(side, inward), "side=$side 从外面看应成立")
        }
    }

    // ---------------------------------------------------------------- 只四角、不要文字

    @Test
    fun `机械臂框里没有数值文字`() {
        // 用户要求：机械臂「只四角不要文字」。渲染器读的就是这个属性 —— 改成非 null 就会画出数字
        for (side in horizontal) {
            assertNull(
                CornerTarget("world", 0, 64, 0, side).label,
                "机械臂不应有任何数值文字（side=$side）",
            )
        }
    }

    @Test
    fun `创造马达的数值标签保留 仍是可调值机器`() {
        // 回归：本轮不能把马达已有的「四角 + 16」弄丢
        assertEquals("16", ValueBoxMath.format(ValueBoxMath.DEFAULT_VALUE))
        assertEquals(16, ValueBoxMath.DEFAULT_VALUE)
        // 马达仍在数值框机器表里（有槽 → 渲染器仍会建四角 + 数值两条实体）
        assertNotNull(ValueBoxMath.slotCenter(Machine.CREATIVE_MOTOR, EAST, SOUTH))
        assertNotNull(ValueBoxMath.slotCenter(Machine.SPEED_CONTROLLER, EAST, SOUTH))
        // 机械臂不在这张表里：它走 CornerTarget 那条只画四角的路径
        assertEquals(2, Machine.entries.size, "数值框机器表只应有马达与调速器")
    }

    // ---------------------------------------------------------------- 回收

    @Test
    fun `同一台同一面判等 换面或换格判不等`() {
        // tick 的静止快路径靠相等判断：判等失败就会每 tick 重建实体（残影 + 发包量暴涨）
        val a = CornerTarget("world", 1, 64, 2, SOUTH)
        val same = CornerTarget("world", 1, 64, 2, SOUTH)
        assertEquals(a, same)
        assertEquals(a.hashCode(), same.hashCode())
        // 换面 → 必须重建（角标要跟着转到那一面）
        assertNotEquals(a, CornerTarget("world", 1, 64, 2, EAST))
        // 换格 → 必须重建（不能把上一台的角标留在原地）
        assertNotEquals(a, CornerTarget("world", 1, 64, 3, SOUTH))
        assertNotEquals(a, CornerTarget("nether", 1, 64, 2, SOUTH))
    }
}
