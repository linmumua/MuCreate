package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ValueBoxBoardMath]：原版 Create ValueSettingsScreen 调值板的几何。
 *
 * 钉住改坏就会在游戏里明显错位的几件事：
 * - 值条宽 294、9 个刻度（反编译常量），否则贴图与钮对不上；
 * - 钮 x 随数值单调递增、正负值走不同行；
 * - 指针反算出的值与钮位置互逆（点哪里就是哪个值）；
 * - 板坐标 ↔ 画布坐标互逆，且与原型菜单同口径。
 */
class ValueBoxBoardMathTest {

    private val m = ValueBoxBoardMath

    @Test
    fun `反编译常量：值条 294 宽、9 个刻度`() {
        assertEquals(294, m.BAR_W)
        assertEquals(9, m.MILESTONES)
    }

    @Test
    fun `钮 x 随数值严格递增`() {
        var last = Double.NEGATIVE_INFINITY
        for (v in 1..256) {
            val x = m.knobX(v)
            assertTrue(x > last, "v=$v x=$x last=$last")
            last = x
        }
    }

    @Test
    fun `钮中心始终落在值条上`() {
        // 值条在板坐标 37..331（右框 x=33 + 4）；原版钮在两端会压到黄铜框上，所以只钉中心
        val barLeft = m.LABEL_W + 21 + 4.0
        val barRight = barLeft + m.BAR_W
        for (v in 1..256) {
            val x = m.knobX(v)
            assertTrue(x in barLeft..barRight, "v=$v x=$x bar=$barLeft..$barRight")
        }
    }

    @Test
    fun `正值在上行、负值在下行`() {
        assertEquals(0, m.rowOf(16))
        assertEquals(1, m.rowOf(-16))
        val (_, yPos) = m.knobCanvas(16)
        val (_, yNeg) = m.knobCanvas(-16)
        assertTrue(yPos > yNeg, "画布 y 向上：正值行应在上方")
    }

    @Test
    fun `板坐标与画布坐标互逆`() {
        for ((bx, by) in listOf(0.0 to 0.0, 100.5 to 13.0, 335.0 to 27.0)) {
            val (cx, cy) = m.boardToCanvas(bx, by)
            val (bx2, by2) = m.canvasToBoard(cx, cy)
            assertEquals(bx, bx2, 1e-9)
            assertEquals(by, by2, 1e-9)
        }
    }

    @Test
    fun `指针点在钮位置上反算回同一个值`() {
        for (v in listOf(1, 16, 32, 96, 200, 256, -1, -64, -256)) {
            val (cx, cy) = m.knobCanvas(v)
            assertEquals(v, m.valueAtCanvas(cx, cy), "v=$v")
        }
    }

    @Test
    fun `板外的点击不算在板上`() {
        val (cx, cy) = m.boardToCanvas(m.BOARD_W / 2.0, m.BOARD_H / 2.0)
        assertTrue(m.onBoard(cx, cy))
        val (ox, oy) = m.boardToCanvas(-30.0, -30.0)
        assertFalse(m.onBoard(ox, oy))
    }

    @Test
    fun `钮上数字只显示大小`() {
        assertEquals("96", m.knobLabel(96))
        assertEquals("96", m.knobLabel(-96))
    }

    @Test
    fun `面板锚点与视角无关：板中心画布坐标恒为常量`() {
        // 用户实测“每次打开位置都不一样”的根因之一是面板位置被当作随视角变化的东西。
        // boardCenterCanvas() 只吃烘焙图常量、不接受任何视角/眼位/命中点输入 —— 因此值恒定。
        val expectedX = (m.BOARD_LEFT + m.BOARD_W / 2.0 - m.CANVAS_W / 2.0) * m.SCALE
        val expectedY = (m.CANVAS_H / 2.0 - (m.BOARD_TOP + m.BOARD_H / 2.0)) * m.SCALE
        val (cx, cy) = m.boardCenterCanvas()
        assertEquals(expectedX, cx, 1e-9)
        assertEquals(expectedY, cy, 1e-9)
        // 反复取值完全一致（纯函数、无隐藏状态），这正是“固定屏幕位置”的前提
        assertEquals(m.boardCenterCanvas(), m.boardCenterCanvas())
        // 板中心换算回板坐标就是板几何中心
        val (bx, by) = m.canvasToBoard(cx, cy)
        assertEquals(m.BOARD_W / 2.0, bx, 1e-9)
        assertEquals(m.BOARD_H / 2.0, by, 1e-9)
    }

    @Test
    fun `字形缩放的 pixelsPerBlock 随运行画布变化`() {
        // ArcMenu 会按 offset.yml 的 distance 重算 ppb（forRuntimeScreen），与烘焙常量 42.7 不同。
        // 用错 ppb 会让整块面板按错误比例缩放；这里钉住 scale 与 ppb 成反比。
        val canvasH = m.size(14.0)
        val atDesign = m.displayScale(canvasH, m.IMAGE_GLYPH_PX, m.PIXELS_PER_BLOCK).toDouble()
        val atRuntime = m.displayScale(canvasH, m.IMAGE_GLYPH_PX, m.PIXELS_PER_BLOCK / 2.0).toDouble()
        assertTrue(atRuntime > atDesign, "ppb 变小 → 需要的世界 scale 变大")
        assertEquals(atDesign * 2.0, atRuntime, 1e-4)
    }

    @Test
    fun `整体缩小到原型 0_8 倍`() {
        // 用户要求「整个调值面板缩小到当前的 0.8 倍」：SCALE = 设计缩放 0.65 × 0.8 = 0.52。
        assertEquals(0.65, m.DESIGN_SCALE, 1e-12)
        assertEquals(0.8, m.PANEL_EXTRA_SCALE, 1e-12)
        assertEquals(0.65 * 0.8, m.SCALE, 1e-12)
        // size 与 boardToCanvas 都按 SCALE 等比缩放（位置与大小一起缩）。
        assertEquals(14.0 * 0.65 * 0.8, m.size(14.0), 1e-12)
        val (cx, _) = m.boardToCanvas(m.BOARD_W / 2.0, m.BOARD_H / 2.0)
        assertEquals((m.BOARD_LEFT + m.BOARD_W / 2.0 - m.CANVAS_W / 2.0) * (0.65 * 0.8), cx, 1e-9)
    }

    @Test
    fun `深度分层：knob 与文字严格在 board 之前且朝玩家递增`() {
        // 修复「拖动时 knob/文字跑到背景板下面」：按法线方向给真实前移，且严格分层。
        val board = m.depthOf(ValueBoxBoardMath.PanelLayer.BOARD)
        val mid = m.depthOf(ValueBoxBoardMath.PanelLayer.MID)
        val knob = m.depthOf(ValueBoxBoardMath.PanelLayer.KNOB)
        val text = m.depthOf(ValueBoxBoardMath.PanelLayer.KNOB_TEXT)
        // 严格递增（值越大越靠近玩家）：board < mid < knob < text
        assertTrue(board < mid, "mid 应在 board 之前")
        assertTrue(mid < knob, "knob 应在 mid 之前")
        assertTrue(knob < text, "文字应在 knob 之前（永远盖在钮上）")
        // 整块面板都 ≤ 0（画布平面或其后）：客户端本地光标画在平面**前方**，因此永远盖在面板之前、
        // 不会被不透明底板盖住（这是 MOUSE 模式仍看不到指针的修复前提）。
        assertTrue(text <= 0.0, "最靠前的文字也不越过画布平面，避免遮挡本地光标")
        // 每层间距 ≥ MIN_LAYER_GAP：真实的法向前移，杜绝 TextDisplay 同平面的随机深度交错。
        assertTrue(mid - board >= m.MIN_LAYER_GAP - 1e-9)
        assertTrue(knob - mid >= m.MIN_LAYER_GAP - 1e-9)
        assertTrue(text - knob >= m.MIN_LAYER_GAP - 1e-9)
    }

    @Test
    fun `深度间距换算成方块足够大、非同一平面`() {
        // 旧实现 z=0.01/0.02 画布单位 ÷ pixelsPerBlock(197) ≈ 5e-5 方块，等同同一平面 → 随机交错。
        val ppb = 197.0
        val gapBlocks = (m.depthOf(ValueBoxBoardMath.PanelLayer.KNOB_TEXT) -
            m.depthOf(ValueBoxBoardMath.PanelLayer.BOARD)) / ppb
        assertTrue(gapBlocks >= 0.02, "board→顶层的法向间距应 ≥0.02 方块，实际 $gapBlocks")
    }
}
