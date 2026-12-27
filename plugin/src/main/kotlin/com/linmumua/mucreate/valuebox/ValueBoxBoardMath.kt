package com.linmumua.mucreate.valuebox

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 原版 Create `ValueSettingsScreen`（创造马达 / 调速器）调值板的纯计算。
 *
 * 常量全部来自反编译：
 * - `KineticScrollValueBehaviour.createBoard`：maxValue=256、milestoneInterval=32、两行 ⟳（正）/ ⟲（负）；
 * - `ValueSettingsScreen.init`：cellWidth = maxValue>128 ? 1 : 2、milestoneSize=4、
 *   valueBarWidth = (max+1)·cell + 1 + milestoneCount·milestoneSize = 294；
 * - `ValueSettingsScreen.getCoordinateOfValue`：钮的 x / 每行中心 y。
 *
 * 坐标分三层：
 * - **板坐标**：烘焙图 `board.png`（335×27）左上角为原点，单位 = Create GUI 像素，y 向下；
 * - **设计坐标**：原型生成器 `tools/gen_valuebox_menu.py` 的 400×160 设计稿，板左上角在 [BOARD_LEFT],[BOARD_TOP]；
 * - **画布坐标**：ArcMenu 画布，原点在中心、y 向上，= (设计 − 画布中心) × [SCALE]。
 * 这三层与原型菜单 `valuebox-prototype.yml` 完全一致，所以插件里画出来的大小 / 位置与进服确认过的原型相同。
 *
 * @author linmumua
 */
object ValueBoxBoardMath {

    const val MAX_VALUE = 256
    const val INTERVAL = 32
    const val CELL_W = 1                       // maxValue > 128
    const val MILESTONE = 4
    const val MILESTONES = MAX_VALUE / INTERVAL + 1          // 9
    const val BAR_W = (MAX_VALUE + 1) * CELL_W + 1 + MILESTONES * MILESTONE // 294
    const val LABEL_W = 12
    const val ROWS = 2
    const val ROW_H = 11

    const val BOARD_W = 335
    const val BOARD_H = 27
    const val KNOB_W = 24
    const val KNOB_H = 14

    /** 原型菜单的画布与缩放（进服确认过的尺寸）。 */
    const val CANVAS_W = 400.0
    const val CANVAS_H = 160.0
    const val PIXELS_PER_BLOCK = 42.7
    const val DISTANCE = 3.0

    /** 原型设计稿的缩放（`valuebox-prototype.yml` 与进服确认时用的就是 0.65）。 */
    const val DESIGN_SCALE = 0.65

    /** 在原型基础上再整体缩小的倍数：用户要求「整个调值面板缩小到当前 0.8 倍」。 */
    const val PANEL_EXTRA_SCALE = 0.8

    /**
     * 实际使用的缩放 = 设计缩放 × 额外缩放 = 0.65 × 0.8 = 0.52。
     *
     * 板坐标→画布坐标、元素尺寸都走 [SCALE]，所以只改这一个数就整体等比缩放（位置与大小一起变），
     * 面板仍以画布中心为基准，不会偏移。
     */
    const val SCALE = DESIGN_SCALE * PANEL_EXTRA_SCALE

    /** 板左上角在设计坐标里的位置（原型 OX-7, OY-3，OX=36、OY=52）。 */
    const val BOARD_LEFT = 29.0
    const val BOARD_TOP = 49.0

    /** 一行的方向：0 = ⟳ 正转，1 = ⟲ 反转。 */
    fun rowOf(value: Int): Int = if (value < 0) 1 else 0

    /** 钮中心的板坐标 x（magnitude 为 1..256）。照抄 getCoordinateOfValue，+7 是左框到原型 OX 的偏移。 */
    fun knobX(magnitude: Int): Double {
        val v = magnitude.coerceIn(1, MAX_VALUE)
        var x = LABEL_W + 18 + 1 + v * CELL_W + ((maxOf(v, 1) - 1) / INTERVAL) * MILESTONE + 1.5
        if (v % INTERVAL == 0) x += MILESTONE / 2.0
        if (v > 0) x += MILESTONE
        return x + 7.0
    }

    /** 行中心的板坐标 y。 */
    fun rowCenterY(row: Int): Double = 8.5 + row.coerceIn(0, ROWS - 1) * ROW_H

    /** 板坐标 → 画布坐标。 */
    fun boardToCanvas(bx: Double, by: Double): Pair<Double, Double> =
        Pair((BOARD_LEFT + bx - CANVAS_W / 2) * SCALE, (CANVAS_H / 2 - (BOARD_TOP + by)) * SCALE)

    /**
     * 面板在画布坐标系里的固定锚点（板中心对应的画布坐标）。
     *
     * **与视角无关**：这里只吃烘焙图常量（[BOARD_LEFT]/[BOARD_TOP]/[BOARD_W]/[BOARD_H]/[SCALE]），
     * 不接受、也不读取任何玩家位置 / 视角朝向 / 命中点。只要画布尺寸不变，每次打开这个值都相同。
     * 面板元素全部以它为基准摆放，因此屏幕位置保持稳定（是否真正“钉在屏幕上”由 ArcMenu 的
     * surface 平面决定 —— 见 ValueBoxFeature 里强制 MOUSE 指针模式的说明）。
     */
    fun boardCenterCanvas(): Pair<Double, Double> = boardToCanvas(BOARD_W / 2.0, BOARD_H / 2.0)

    /** 画布坐标 → 板坐标（指针反算）。 */
    fun canvasToBoard(cx: Double, cy: Double): Pair<Double, Double> =
        Pair(cx / SCALE + CANVAS_W / 2 - BOARD_LEFT, CANVAS_H / 2 - cy / SCALE - BOARD_TOP)

    /**
     * 指针所在板坐标 → 最近的带符号数值（同 Create getClosestCoordinate：先挑最近行，再挑最近值）。
     * 行 0 得正值、行 1 得负值；值域 ±[1,256]，没有 0。
     */
    fun valueAt(bx: Double, by: Double): Int {
        val row = (0 until ROWS).minBy { abs(rowCenterY(it) - by) }
        var best = 1
        var bestD = Double.MAX_VALUE
        for (v in 1..MAX_VALUE) {
            val d = abs(knobX(v) - bx)
            if (d < bestD) { bestD = d; best = v }
        }
        return if (row == 0) best else -best
    }

    /** 钮中心的画布坐标。 */
    fun knobCanvas(value: Int): Pair<Double, Double> {
        val v = ValueBoxMath.clamp(value)
        return boardToCanvas(knobX(abs(v)), rowCenterY(rowOf(v)))
    }

    /** 钮上显示的数字（只显示大小，方向由所在行表示，同原版）。 */
    fun knobLabel(value: Int): String = abs(ValueBoxMath.clamp(value)).toString()

    /** 设计尺寸 → 画布尺寸。 */
    fun size(design: Double): Double = design * SCALE

    // ---------------------------------------------------------------- 前后层次（法向深度偏移）

    /**
     * 面板元素的层级。绘制时用 [depthOf] 取各自的深度偏移（画布法线单位，正=朝玩家）。
     *
     * 顺序即覆盖顺序：[BOARD] 最靠后（被所有元素盖住），[KNOB]/[KNOB_TEXT] 最靠前。
     */
    enum class PanelLayer { BOARD, MID, KNOB, KNOB_TEXT }

    /** 相邻两层的最小深度间距（画布单位）。用来保证「真实的法向前移」，杜绝同平面随机交错。 */
    const val MIN_LAYER_GAP = 2.0

    /**
     * 底板基准深度（画布单位，负=远离玩家，即退到画布平面**之后**）。
     *
     * 为什么要退到平面之后：ArcMenu 的本地光标由客户端着色器画在画布平面**前方**一条极薄的带里
     * （`cursor_projection.glsl` 的 `front = distance − cursorZ/ppb`，约比平面近 0.02~0.03 方块）。
     * 只要整块面板都在平面或其后，光标就永远在面板**之前**、不会被那块不透明底板（board.png）
     * 盖住 —— 这正是修复「MOUSE 模式仍看不到 ArcMenu 指针」的关键：旧代码把元素放在平面 depth=0，
     * 且各元素只差 0.01~0.02 画布单位（≈0.00005 方块，等同同一平面），既和光标抢深度、元素之间也
     * 随机交错。
     */
    const val DEPTH_BOARD = -8.0

    /** 中间层（⟳/⟲ 标签、标题、提示）：比 board 靠前 [MIN_LAYER_GAP]。 */
    const val DEPTH_MID = DEPTH_BOARD + MIN_LAYER_GAP          // -6.0

    /** 滑块钮：比中间层再靠前 [MIN_LAYER_GAP]，保证始终盖在 board/标签之上。 */
    const val DEPTH_KNOB = DEPTH_MID + MIN_LAYER_GAP           // -4.0

    /** 钮上数字：最靠前（仍 ≤ 0，即仍在画布平面之后、光标之前），永远盖在钮上。 */
    const val DEPTH_KNOB_TEXT = DEPTH_KNOB + MIN_LAYER_GAP     // -2.0

    /** 某层相对画布平面的法向深度偏移（画布单位，正=朝玩家）。见 [PanelLayer] 与各 `DEPTH_*` 说明。 */
    fun depthOf(layer: PanelLayer): Double = when (layer) {
        PanelLayer.BOARD -> DEPTH_BOARD
        PanelLayer.MID -> DEPTH_MID
        PanelLayer.KNOB -> DEPTH_KNOB
        PanelLayer.KNOB_TEXT -> DEPTH_KNOB_TEXT
    }

    /** 一个字体像素在 TextDisplay（scale=1）下的世界长度：1/40 方块。 */
    const val FONT_PX_BLOCKS = 0.025

    /** ArcMenu 图片字形的位图高度（generated/.../font/images.json：height 8、ascent 4）。 */
    const val IMAGE_GLYPH_PX = 8.0

    /**
     * 让 TextDisplay 上一个 [fontPx] 高的字形在画布上显示成 [canvasUnits] 高所需的等比 scale。
     * 画布单位 → 方块：除以 [pixelsPerBlock]（[com.fentai.arcmenu.api.ArcMenuSurface.toWorld] 同口径）。
     *
     * 必须传入**运行期 surface 实际使用的** pixelsPerBlock：ArcMenu 会按 `offset.yml` 的
     * `mouse/touch.distance` 把设计画布的 ppb 重算（`forRuntimeScreen`），与烘焙时写死的 42.7 不同。
     * 用错会让整块面板按错误比例缩放。缺省退回设计常量仅供离线测试 / 兼容。
     */
    fun displayScale(canvasUnits: Double, fontPx: Double, pixelsPerBlock: Double = PIXELS_PER_BLOCK): Float =
        (canvasUnits / pixelsPerBlock / (fontPx * FONT_PX_BLOCKS)).toFloat()

    /** 默认字体大写字母高 7 像素、行高 10 像素。 */
    const val TEXT_CAP_PX = 7.0
    const val TEXT_LINE_PX = 10.0

    /**
     * TextDisplay 的原点在文字底边。要让字形中心落在锚点上，原点需下移半个字形高。
     * 图片字形：显示高 [canvasH]，下移 canvasH/2。
     */
    fun glyphCenterOffset(canvasH: Double): Double = canvasH / 2

    /** 文字：按大写高 [canvasH] 缩放后整行高 = canvasH·10/7，下移半行。 */
    fun textCenterOffset(canvasH: Double): Double = canvasH * TEXT_LINE_PX / TEXT_CAP_PX / 2

    /** 指针画布坐标是否落在板上（含一点余量），落在外面的点击不改值。 */
    fun onBoard(cx: Double, cy: Double): Boolean {
        val (bx, by) = canvasToBoard(cx, cy)
        return bx >= -2 && bx <= BOARD_W + 2 && by >= -2 && by <= BOARD_H + 2
    }

    /** 指针画布坐标 → 带符号数值（同 Create：点哪一行、哪一格就是哪个值）。 */
    fun valueAtCanvas(cx: Double, cy: Double): Int {
        val (bx, by) = canvasToBoard(cx, cy)
        return valueAt(bx, by)
    }

    /** 一个画布像素四舍五入（便于测试比较）。 */
    fun round3(v: Double): Double = (v * 1000).roundToInt() / 1000.0
}
