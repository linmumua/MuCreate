package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 数值框显示的尺寸换算 [ValueBoxDisplayMath]。
 *
 * 钉住「整个数值框是 6×6 纹理像素 = 6/16 格」「5 像素字形缩放到该高度」「1 字体像素 = 1/40 格」，
 * 改坏任一条都会让马达面上的数值框变大或变形。
 */
class ValueBoxDisplayMathTest {

    private val m = ValueBoxDisplayMath

    @Test
    fun `数值框是 6 纹理像素 即 6 分之 16 格`() {
        assertEquals(6.0, m.VALUE_BOX_PX)
        assertEquals(0.375, m.BOX_BLOCKS, 1e-9)
    }

    @Test
    fun `5 像素空心边框缩放到框大小`() {
        val scale = m.scaleForGlyph(5.0)
        // 5 字体像素 * 1/40 格/像素 * scale 应等于整框边长
        assertEquals(m.BOX_BLOCKS, m.blocksForFontPx(5.0, scale), 1e-9)
        // scale 约等于 3（0.375 / (5/40)）
        assertEquals(3.0, scale.toDouble(), 1e-6)
    }

    @Test
    fun `字体像素换算：8 像素在 scale 0_42 下约 0_084 格 小于整框`() {
        val blocks = m.blocksForFontPx(8.0, 0.42f)
        assertEquals(0.084, blocks, 1e-6)
        assertEquals(true, blocks < m.BOX_BLOCKS)
    }

    @Test
    fun `居中偏移是半个字高`() {
        assertEquals(m.BOX_BLOCKS / 2, m.centerOffset(m.BOX_BLOCKS), 1e-9)
    }

    @Test
    fun `6x6 四角框的墨迹中心按客户端排版计算 平移后正好落在槽中心`() {
        // 边框必须居中在面上：之前只下移半个字高、不管水平 1-W/2 偏移与 ascent，框偏左上
        val scale = m.scaleForGlyph(m.CORNER_PX)
        assertEquals(2.5, scale.toDouble(), 1e-6)
        val (x, y) = m.inkCenter(m.CORNER_PX + 1, m.CORNER_PX, 7.0 - m.CORNER_ASCENT, m.CORNER_PX, scale)
        // x = (1 - 7/2 + 3) * 2.5/40 = 0.5 * 0.0625；y = (height - (墨迹顶+墨迹高/2)) * 0.0625
        // height = 1 × LINE_PX - 1 = 9；墨迹顶 = 7-6 = 1，墨迹高 = 6 → y = (9 - 1 - 3) * 0.0625 = 5 * 0.0625
        assertEquals(0.03125, x, 1e-9)
        assertEquals(0.3125, y, 1e-9)
        // 框边长仍是 6/16 格
        assertEquals(m.BOX_BLOCKS, m.blocksForFontPx(m.CORNER_PX, scale), 1e-9)
    }

    @Test
    fun `数值墨迹中心与边框中心重合（容差 0_25 像素）`() {
        // 用 26.x 客户端 TextDisplayRenderer 的排版单独写一遍「真实墨迹中心」，与生产 inkCenter 对照。
        // 边框：6×6 四角括号，advance=7、墨迹宽 6、墨迹顶 7-ascent=1、墨迹高 6；
        // 数字：默认字体数字 advance=6、墨迹宽 5、墨迹顶 7-ascent=0（ascii.png ascent=7）、墨迹高 7。
        val boxScale = m.scaledScaleForGlyph(m.CORNER_PX)     // 2.25
        val labelScale = (0.42 * m.SCALE_FACTOR).toFloat()    // 0.378

        fun refX(adv: Double, inkW: Double, scale: Float) = (1.0 - adv / 2 + inkW / 2) * (scale / 40.0)
        fun refY(top: Double, h: Double, scale: Float) = ((1 * m.LINE_PX - 1) - (top + h / 2)) * (scale / 40.0)

        val boxRefX = refX(m.CORNER_PX + 1, m.CORNER_PX, boxScale)
        val boxRefY = refY(7.0 - m.CORNER_ASCENT, m.CORNER_PX, boxScale)
        val digitRefX = refX(6.0, 5.0, labelScale)
        val digitRefY = refY(0.0, 7.0, labelScale)

        // 生产 inkCenter 必须与真实排版一致（否则边框/数字的平移会各自偏、彼此不重合）
        val (bcx, bcy) = m.inkCenter(m.CORNER_PX + 1, m.CORNER_PX, 7.0 - m.CORNER_ASCENT, m.CORNER_PX, boxScale)
        val (dcx, dcy) = m.inkCenter(6.0, 5.0, 0.0, 7.0, labelScale)
        assertEquals(boxRefX, bcx, 1e-12)
        assertEquals(boxRefY, bcy, 1e-12)
        assertEquals(digitRefX, dcx, 1e-12)
        assertEquals(digitRefY, dcy, 1e-12)

        // 两个 TextDisplay 都放在同一个实体原点、各自平移 -inkCenter：渲染后墨迹中心的世界偏移 =
        // 真实墨迹偏移 - inkCenter。二者相减即数字墨迹中心相对边框中心的偏差，必须 ≤ 0.25 字体像素。
        val dx = (digitRefX - dcx) - (boxRefX - bcx)
        val dy = (digitRefY - dcy) - (boxRefY - bcy)
        val tol = 0.25 / m.FONT_PX_PER_BLOCK
        assertEquals(0.0, dx, tol)
        assertEquals(0.0, dy, tol)
    }

    // ---------------------------------------------------------------- 用户实测的内收 / 缩放 / 上移

    private val UP = Triple(0, 1, 0)
    private val DOWN = Triple(0, -1, 0)
    private val NORTH = Triple(0, 0, -1)
    private val SOUTH = Triple(0, 0, 1)
    private val EAST = Triple(1, 0, 0)
    private val WEST = Triple(-1, 0, 0)
    private val PX = 1.0 / 16.0

    private fun assertVec(expected: DoubleArray, actual: DoubleArray, msg: String) {
        for (i in 0..2) assertEquals(expected[i], actual[i], 1e-9, "$msg[$i]")
    }

    @Test
    fun `用户给定常量 内收 2px 缩放 0_9 上移 3px`() {
        assertEquals(2.0, m.INSET_PX)
        assertEquals(0.9, m.SCALE_FACTOR)
        assertEquals(3.0, m.LIFT_PX)
    }

    @Test
    fun `缩放后框边长是 6 分之 16 乘 0_9`() {
        assertEquals(6.0 / 16.0 * 0.9, m.SCALED_BOX_BLOCKS, 1e-9)
        val scale = m.scaledScaleForGlyph(m.CORNER_PX)
        // 6 字体像素的四角字形在该 scale 下的世界边长必须正好是缩放后的框边长
        assertEquals(m.SCALED_BOX_BLOCKS, m.blocksForFontPx(m.CORNER_PX, scale), 1e-9)
        assertEquals(2.25, scale.toDouble(), 1e-6)
    }

    @Test
    fun `竖放四个侧面 向内收 2px 且世界向上 3px`() {
        // 上移必须是世界 +Y，内收必须是该面法线的反方向；两者正交，互不吞量
        assertVec(doubleArrayOf(0.0, 3 * PX, -2 * PX), m.displayOffset(UP, SOUTH), "south")
        assertVec(doubleArrayOf(0.0, 3 * PX, 2 * PX), m.displayOffset(UP, NORTH), "north")
        assertVec(doubleArrayOf(-2 * PX, 3 * PX, 0.0), m.displayOffset(UP, EAST), "east")
        assertVec(doubleArrayOf(2 * PX, 3 * PX, 0.0), m.displayOffset(UP, WEST), "west")
    }

    @Test
    fun `横放时上移换成外壳局部的出轴方向 而不是世界 +Y`() {
        // 出轴朝东：顶面上移 → +X（不是 +Y，否则会把框推出面外）
        assertVec(doubleArrayOf(3 * PX, -2 * PX, 0.0), m.displayOffset(EAST, UP), "east/up")
        // 出轴朝西 → -X
        assertVec(doubleArrayOf(-3 * PX, -2 * PX, 0.0), m.displayOffset(WEST, UP), "west/up")
        // 出轴朝南 → +Z；朝北 → -Z
        assertVec(doubleArrayOf(0.0, -2 * PX, 3 * PX), m.displayOffset(SOUTH, UP), "south/up")
        assertVec(doubleArrayOf(0.0, -2 * PX, -3 * PX), m.displayOffset(NORTH, UP), "north/up")
        // 挂顶（出轴朝下）→ 世界 -Y
        assertVec(doubleArrayOf(0.0, -3 * PX, -2 * PX), m.displayOffset(DOWN, SOUTH), "down/south")
    }

    @Test
    fun `横放两个侧面 世界上移 3px 且沿出轴净位移为 0（回到原版面中心）`() {
        // 用户实测：横放侧面框偏下，需世界上移 3px；水平方向之前多加了沿出轴 6px（贴到出轴一端），
        // 反向/收回后沿出轴净位移为 0 —— 框落回原版 getLocalOffset 的面中心。内收仍是 2px。
        val cases = listOf(
            Triple(EAST, SOUTH, doubleArrayOf(0.0, 3 * PX, -2 * PX)),
            Triple(EAST, NORTH, doubleArrayOf(0.0, 3 * PX, 2 * PX)),
            Triple(WEST, SOUTH, doubleArrayOf(0.0, 3 * PX, -2 * PX)),
            Triple(WEST, NORTH, doubleArrayOf(0.0, 3 * PX, 2 * PX)),
            Triple(SOUTH, EAST, doubleArrayOf(-2 * PX, 3 * PX, 0.0)),
            Triple(SOUTH, WEST, doubleArrayOf(2 * PX, 3 * PX, 0.0)),
            Triple(NORTH, EAST, doubleArrayOf(-2 * PX, 3 * PX, 0.0)),
            Triple(NORTH, WEST, doubleArrayOf(2 * PX, 3 * PX, 0.0)),
        )
        for ((f, s, e) in cases) assertVec(e, m.displayOffset(f, s), "f=$f s=$s")
    }

    @Test
    fun `横放顶面不吃侧面补偿`() {
        for (f in listOf(EAST, WEST, SOUTH, NORTH)) {
            val o = m.displayOffset(f, UP)
            assertVec(doubleArrayOf(f.first * 3 * PX, -2 * PX, f.third * 3 * PX), o, "f=$f/up")
        }
    }

    @Test
    fun `上移方向总在面内 内收量不受影响`() {
        val dirs = listOf(UP, DOWN, NORTH, SOUTH, EAST, WEST)
        for (f in dirs) for (s in dirs) {
            if (ValueBoxMath.axisOf(f) == ValueBoxMath.axisOf(s)) continue
            val o = m.displayOffset(f, s)
            val alongNormal = o[0] * s.first + o[1] * s.second + o[2] * s.third
            assertEquals(-2 * PX, alongNormal, 1e-9, "f=$f s=$s")
        }
    }
}
