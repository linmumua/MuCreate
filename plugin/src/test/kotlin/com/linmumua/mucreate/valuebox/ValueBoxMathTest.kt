package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 数值框纯函数：数据来自 Create 6.0.10 反编译。
 * 这些断言钉住「准星落在哪里才算对准槽」与「滚一格改多少」，改坏判定或步进会直接变红。
 */
class ValueBoxMathTest {

    private val UP = Triple(0, 1, 0)
    private val DOWN = Triple(0, -1, 0)
    private val NORTH = Triple(0, 0, -1)
    private val SOUTH = Triple(0, 0, 1)
    private val EAST = Triple(1, 0, 0)
    private val WEST = Triple(-1, 0, 0)

    // ---------------------------------------------------------------- 面是否有槽

    @Test
    fun `马达的出轴面与背面没有槽`() {
        // 出轴朝东：东西两面是轴所在的轴线，Create isSideActive 排除
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, EAST, EAST))
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, EAST, WEST))
        assertTrue(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, EAST, NORTH))
        assertTrue(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, EAST, UP))
    }

    /**
     * 渲染器的马达 facing 取自锚点 clip（[com.linmumua.mucreate.gear.GearType.shaftDirOf]），不是 clip 安装面本身。
     * 旧代码用 shaftDirOfClip（安装面）当 FACING，横放马达的「背面大黑板」会被当成侧面显示数值框。
     */
    @Test
    fun `马达 facing 取出轴方向而非安装面`() {
        val gt = com.linmumua.mucreate.gear.GearType.Companion
        // 贴东墙放（clip=spin_x，安装面朝东）→ 出轴朝西：东西两面无槽，底面无槽，南北与顶面有槽
        val wall = assertNotNull(gt.shaftDirOf(com.linmumua.mucreate.gear.GearType.CREATIVE_MOTOR, "spin_x"))
        assertEquals(WEST, wall)
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, wall, EAST))
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, wall, WEST))
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, wall, DOWN))
        for (side in listOf(NORTH, SOUTH, UP)) assertTrue(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, wall, side), "side=$side")
        // 地面放（clip=spin）→ 出轴朝上：上下两面无槽，四个侧面有槽
        val ground = assertNotNull(gt.shaftDirOf(com.linmumua.mucreate.gear.GearType.CREATIVE_MOTOR, "spin"))
        assertEquals(UP, ground)
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, ground, UP))
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, ground, DOWN))
    }

    @Test
    fun `水平马达的底面没有槽，竖直马达的四个侧面都有`() {
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, NORTH, DOWN))
        for (side in listOf(NORTH, SOUTH, EAST, WEST)) {
            assertTrue(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, UP, side), "side=$side")
        }
    }

    /**
     * 竖放外壳用横放模型 creative_motor/block 转上来，脚座（flap_display 黑色横纹，模型 -Y）落到某个水平面，
     * 原版横放排除 DOWN 正是脚座面 → 竖放时排除脚座所在的那一面，其余三个侧面保留。
     */
    @Test
    fun `竖放马达的脚座面没有槽 随外壳 yaw 走`() {
        assertEquals(SOUTH, ValueBoxMath.casingFootOf(UP, 0f))
        assertEquals(WEST, ValueBoxMath.casingFootOf(UP, 90f))
        assertEquals(NORTH, ValueBoxMath.casingFootOf(UP, 180f))
        assertEquals(EAST, ValueBoxMath.casingFootOf(UP, 270f))
        assertEquals(SOUTH, ValueBoxMath.casingFootOf(UP, null))
        // 挂顶 rotation 90,0,0：脚座 -Y → -Z，再随 yaw
        assertEquals(NORTH, ValueBoxMath.casingFootOf(DOWN, 0f))
        assertEquals(WEST, ValueBoxMath.casingFootOf(DOWN, 270f))
        // 横放：脚座就是世界 DOWN，由原版规则处理
        assertNull(ValueBoxMath.casingFootOf(EAST, 90f))

        val foot = ValueBoxMath.casingFootOf(UP, 0f)
        assertFalse(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, UP, SOUTH, foot))
        for (side in listOf(NORTH, EAST, WEST)) {
            assertTrue(ValueBoxMath.sideActive(Machine.CREATIVE_MOTOR, UP, side, foot), "side=$side")
        }
    }

    @Test
    fun `调速器只有与输入轴垂直的两个水平面有槽`() {
        // 输入轴为 X：槽在南北面；顶 / 底 / 东 / 西都没有
        val axisX = EAST
        assertTrue(ValueBoxMath.sideActive(Machine.SPEED_CONTROLLER, axisX, NORTH))
        assertTrue(ValueBoxMath.sideActive(Machine.SPEED_CONTROLLER, axisX, SOUTH))
        assertFalse(ValueBoxMath.sideActive(Machine.SPEED_CONTROLLER, axisX, EAST))
        assertFalse(ValueBoxMath.sideActive(Machine.SPEED_CONTROLLER, axisX, UP))
        assertFalse(ValueBoxMath.sideActive(Machine.SPEED_CONTROLLER, axisX, DOWN))
    }

    // ---------------------------------------------------------------- 槽中心

    @Test
    fun `调速器槽中心在面上方 3 像素、内缩半像素`() {
        val c = assertNotNull(ValueBoxMath.slotCenter(Machine.SPEED_CONTROLLER, EAST, SOUTH))
        assertEquals(0.5, c[0], 1e-9)
        assertEquals(11.0 / 16, c[1], 1e-9)
        assertEquals(15.5 / 16, c[2], 1e-9)
    }

    @Test
    fun `马达槽中心内缩 3_5 像素并向背面偏 1 像素`() {
        // 出轴朝东、看北面：Create voxel(8,8,12.5) 旋到北面 → z = 3.5px；getLocalOffset 沿 FACING 再 -1px → x = 7px
        val c = assertNotNull(ValueBoxMath.slotCenter(Machine.CREATIVE_MOTOR, EAST, NORTH))
        assertEquals(7.0 / 16, c[0], 1e-9)
        assertEquals(0.5, c[1], 1e-9)
        assertEquals(3.5 / 16, c[2], 1e-9)
    }

    @Test
    fun `无槽的面不给槽中心`() {
        assertNull(ValueBoxMath.slotCenter(Machine.SPEED_CONTROLLER, EAST, UP))
    }

    // ---------------------------------------------------------------- 命中判定

    @Test
    fun `命中点在槽矩形内才算对准`() {
        // 调速器南面槽中心 (0.5, 0.6875)；半宽 0.25
        val f = Machine.SPEED_CONTROLLER
        assertTrue(ValueBoxMath.hitsBox(f, EAST, SOUTH, doubleArrayOf(0.5, 0.6875, 1.0)))
        assertTrue(ValueBoxMath.hitsBox(f, EAST, SOUTH, doubleArrayOf(0.74, 0.45, 1.0)))
        // 横向出界
        assertFalse(ValueBoxMath.hitsBox(f, EAST, SOUTH, doubleArrayOf(0.76, 0.6875, 1.0)))
        // 面中心（y=0.5）仍在槽内，但面下沿（y=0.4）已出界：槽中心不是面中心
        assertTrue(ValueBoxMath.hitsBox(f, EAST, SOUTH, doubleArrayOf(0.5, 0.5, 1.0)))
        assertFalse(ValueBoxMath.hitsBox(f, EAST, SOUTH, doubleArrayOf(0.5, 0.4, 1.0)))
    }

    @Test
    fun `法线方向的深度不参与判定`() {
        // 命中点在外表面 z=1.0，槽在 z=0.97：投影到面内比较，不能因为深度差判失败
        assertTrue(ValueBoxMath.hitsBox(Machine.SPEED_CONTROLLER, EAST, SOUTH, doubleArrayOf(0.5, 0.7, 1.0)))
    }

    @Test
    fun `马达判定中心跟随显示偏移 横放侧面上移且沿出轴不偏`() {
        // 出轴朝东看南面：槽中心 (7/16, 8/16) + 偏移 (0, 3/16) → (7/16, 11/16)
        val m = Machine.CREATIVE_MOTOR
        assertTrue(ValueBoxMath.hitsBox(m, EAST, SOUTH, doubleArrayOf(0.4375, 0.6875, 1.0)))
        // 判定中心已上移 3px：x=槽中心 7/16，y=11/16；y=0.5 仍在 1/4 内、y=0.4 已出界
        assertTrue(ValueBoxMath.hitsBox(m, EAST, SOUTH, doubleArrayOf(0.4375, 0.5, 1.0)))
        assertFalse(ValueBoxMath.hitsBox(m, EAST, SOUTH, doubleArrayOf(0.4375, 0.4, 1.0)))
        // 沿出轴净偏移 0：横向判定中心就是槽中心 x=7/16，偏到 12/16 就出界
        assertFalse(ValueBoxMath.hitsBox(m, EAST, SOUTH, doubleArrayOf(0.75, 0.6875, 1.0)))
        // 竖放南面：槽中心 y = 7/16，上移 3px → 10/16
        assertTrue(ValueBoxMath.hitsBox(m, UP, SOUTH, doubleArrayOf(0.5, 0.625, 1.0)))
        assertFalse(ValueBoxMath.hitsBox(m, UP, SOUTH, doubleArrayOf(0.5, 0.36, 1.0)))
    }

    @Test
    fun `看无槽的面永远不命中`() {
        assertFalse(ValueBoxMath.hitsSlot(Machine.SPEED_CONTROLLER, EAST, UP, doubleArrayOf(0.5, 1.0, 0.5)))
        assertFalse(ValueBoxMath.hitsBox(Machine.SPEED_CONTROLLER, EAST, UP, doubleArrayOf(0.5, 1.0, 0.5)))
    }

    // ---------------------------------------------------------------- 拖动映射 / 钳位

    @Test
    fun `向右拖增大，向左拖减小，每 DRAG_PX_PER_STEP 像素一档`() {
        val p = ValueBoxMath.DRAG_PX_PER_STEP
        assertEquals(16, ValueBoxMath.dragValue(16, 0.0))
        assertEquals(17, ValueBoxMath.dragValue(16, p))
        assertEquals(26, ValueBoxMath.dragValue(16, 10 * p))
        assertEquals(6, ValueBoxMath.dragValue(16, -10 * p))
    }

    @Test
    fun `灵敏度参数按比例缩放位移`() {
        // 4 像素一档：拖 40 像素 = 10 档；拖 1 像素四舍五入为 0 档
        assertEquals(26, ValueBoxMath.dragValue(16, 40.0, pxPerStep = 4.0))
        assertEquals(16, ValueBoxMath.dragValue(16, 1.0, pxPerStep = 4.0))
        assertEquals(17, ValueBoxMath.dragValue(16, 2.0, pxPerStep = 4.0))
    }

    @Test
    fun `拖过 +1 直接到 -1，不经过 0（拖动即可反转方向）`() {
        val p = ValueBoxMath.DRAG_PX_PER_STEP
        assertEquals(1, ValueBoxMath.dragValue(2, -p))
        assertEquals(-1, ValueBoxMath.dragValue(1, -p))
        assertEquals(-1, ValueBoxMath.dragValue(2, -2 * p))
        assertEquals(1, ValueBoxMath.dragValue(-1, p))
        // 负方向继续左拖 = 反向转速变大
        assertEquals(-5, ValueBoxMath.dragValue(-1, -4 * p))
        // 整个区间连续：从 -3 右拖 6 档 → -2, -1, 1, 2, 3, 4
        assertEquals(4, ValueBoxMath.dragValue(-3, 6 * p))
    }

    @Test
    fun `拖动钳在正负 256 两端，拖再远也不越界`() {
        assertEquals(256, ValueBoxMath.dragValue(250, 1e6))
        assertEquals(-256, ValueBoxMath.dragValue(-250, -1e6))
        assertEquals(-256, ValueBoxMath.dragValue(256, -1e6))
    }

    @Test
    fun `以抓取时的值为基准，同一位移结果固定（不累加误差）`() {
        // 指针来回移动后回到原点 → 值回到抓取值
        assertEquals(16, ValueBoxMath.dragValue(16, 0.4))
        assertEquals(16, ValueBoxMath.dragValue(16, -0.4))
    }

    @Test
    fun `钳位：0 视为 +1，绝对值不超过 256`() {
        assertEquals(1, ValueBoxMath.clamp(0))
        assertEquals(-256, ValueBoxMath.clamp(-999))
        assertEquals(256, ValueBoxMath.clamp(999))
        assertEquals(1, ValueBoxMath.dragValue(0, 0.0))
    }

    @Test
    fun `显示只给绝对值`() {
        assertEquals("16", ValueBoxMath.format(-16))
    }
}
