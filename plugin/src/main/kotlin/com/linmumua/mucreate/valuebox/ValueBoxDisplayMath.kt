package com.linmumua.mucreate.valuebox

/**
 * 数值框显示（[ValueBoxRenderer]）的尺寸换算，纯函数、可单测。
 *
 * 两个「像素」口径要分清：
 * - **方块纹理像素**：原版方块模型 16 px / 格（[TEX_PX_PER_BLOCK]），数值框是 6×6 纹理像素；
 * - **TextDisplay 字体像素**：世界里的文字 1 字体像素 = 1/40 格（[FONT_PX_PER_BLOCK]）。
 * 位图字形按字体像素定义高度，所以要按 [FONT_PX_PER_BLOCK] 换算到方块，再对齐到 [BOX_BLOCKS]。
 */
object ValueBoxDisplayMath {

    /** 原版方块模型：16 纹理像素 / 格。 */
    const val TEX_PX_PER_BLOCK = 16.0

    /** 世界文字：1 TextDisplay 字体像素 = 1/40 格。 */
    const val FONT_PX_PER_BLOCK = 40.0

    /** 原版数值框边长（纹理像素）：6×6。 */
    const val VALUE_BOX_PX = 6.0

    /** 整个数值框边长（格）：6/16 = 0.375。 */
    val BOX_BLOCKS: Double = VALUE_BOX_PX / TEX_PX_PER_BLOCK

    /**
     * 让一个 [glyphPx] 字体像素高的位图字形显示成 [BOX_BLOCKS] 格所需的等比 scale。
     */
    fun scaleForGlyph(glyphPx: Double): Float =
        (BOX_BLOCKS / (glyphPx / FONT_PX_PER_BLOCK)).toFloat()

    /** 给定字号 scale，[fontPx] 字体像素高在世界上占几格。 */
    fun blocksForFontPx(fontPx: Double, scale: Float): Double =
        fontPx / FONT_PX_PER_BLOCK * scale

    /** TextDisplay 原点在底边：要居中需把实体下移半个字高（格）。 */
    fun centerOffset(blocks: Double): Double = blocks / 2

    /** 用户实测调整：框沿面法线向方块内收的距离（纹理像素）。 */
    const val INSET_PX = 2.0

    /** 用户实测调整：框 + 数值整体缩放倍数。 */
    const val SCALE_FACTOR = 0.9

    /** 用户实测调整：竖放（出轴朝上）时整体上移的距离（纹理像素）。 */
    const val LIFT_PX = 3.0

    /** 缩放后的框边长（格）= 6/16 × 0.9。 */
    val SCALED_BOX_BLOCKS: Double = BOX_BLOCKS * SCALE_FACTOR

    /** 让 [glyphPx] 字体像素高的字形显示成 [SCALED_BOX_BLOCKS] 格所需的 scale。 */
    fun scaledScaleForGlyph(glyphPx: Double): Float =
        (SCALED_BOX_BLOCKS / (glyphPx / FONT_PX_PER_BLOCK)).toFloat()

    /**
     * 相对「槽中心投影到外表面」那一点的显示偏移（格，世界坐标）。
     *
     * - 内收：`-side × INSET_PX/16`；
     * - 上移：竖放（FACING=UP）是世界 +Y。外壳地面变体 `rotation: -90,0,0` 把模型 +Z（出轴端）转到 +Y，
     *   所以竖放的「上」= 外壳局部的出轴方向；横放 / 挂顶时外壳按 FACING 转过去，同一个局部方向
     *   就是 FACING 本身：东 → +X、西 → -X、南 → +Z、北 → -Z、挂顶（FACING=DOWN）→ -Y。
     *   FACING 轴与有槽面的轴必不相同（sideActive 保证），因此这一步总在面内，不会改变内收量。
     *
     * - 横放侧面补偿（用户实测）：FACING 水平且显示面也水平（两个侧面）时，加世界 +Y [SIDE_LIFT_PX]；
     *   沿出轴方向则把 base 里 `facing×LIFT`（对竖放 / 顶面是「局部上」方向，对侧面只是沿轴水平分量）
     *   抵消掉，使沿出轴净位移为 [SIDE_SHAFT_PX]（默认 0 = 原版面中心）。顶面（side = UP）与竖放不受影响。
     *
     * @param facing 马达 FACING（出轴方向）
     * @param side 显示的面法线
     */
    fun displayOffset(facing: Triple<Int, Int, Int>, side: Triple<Int, Int, Int>): DoubleArray {
        val inset = INSET_PX / TEX_PX_PER_BLOCK
        val lift = LIFT_PX / TEX_PX_PER_BLOCK
        val o = doubleArrayOf(
            -side.first * inset + facing.first * lift,
            -side.second * inset + facing.second * lift,
            -side.third * inset + facing.third * lift,
        )
        if (facing.second == 0 && side.second == 0) {
            // 横放两个侧面：
            // 1) 世界 +Y 上移 SIDE_LIFT_PX（用户实测确认正确）；
            // 2) 沿出轴方向：原版 MotorValueBox.getLocalOffset = voxel(8,8,12.5)（面中心）再 −facing×1px，
            //    那 −1px 已经算在 slotCenter 里，所以侧面额外的沿出轴净位移应为 0 —— base 的 facing 分量
            //    （本意是“局部上”，只对竖放/顶面成立）在侧面上要抵消掉，框才落回原版居中的位置。
            //    之前误把它累加成 +facing 6px，导致框贴到出轴那一端（用户反馈“位置反了、应在另一边”）。
            val netAlong = SIDE_SHAFT_PX / TEX_PX_PER_BLOCK
            o[0] -= facing.first * (lift + netAlong)
            o[2] -= facing.third * (lift + netAlong)
            o[1] += SIDE_LIFT_PX / TEX_PX_PER_BLOCK
        }
        return o
    }

    /** 用户实测调整：横放马达两个侧面额外的世界上移（纹理像素）。 */
    const val SIDE_LIFT_PX = 3.0

    /**
     * 横放马达两个侧面沿出轴方向的净位移（纹理像素）：正数 = 朝 −facing（出轴背面），0 = 原版面中心。
     *
     * 依据 create-1.21.1-6.0.10.jar 反编译：`CreativeMotorBlockEntity$MotorValueBox.getSouthLocation()`
     * = voxel(8,8,12.5)（x/y 都在面中心），`getLocalOffset` 再 `+ facing.normal × −0.0625`（沿 −facing 1px）。
     * 即原版横放时数值框就在面的**正中**（仅朝背面偏 1px，且这 1px 已含在 slotCenter 内）。因此这里再额外
     * 沿出轴平移应为 0；之前 +6px 方向反了，把它改回 0（框回到面中心）。
     */
    const val SIDE_SHAFT_PX = 0.0

    /** 四角括号位图边长（字体像素），与 configuration/images/valuebox.yml 的 height 一致。 */
    const val CORNER_PX = 6.0

    /** 四角括号位图 ascent，与 valuebox.yml 的 ascent 一致（= 高度 → 字形底边落在基线上）。 */
    const val CORNER_ASCENT = 6.0

    /** TextDisplay 每行高度（字体像素）：客户端 `lineHeight 9 + 1`。 */
    const val LINE_PX = 10.0

    /**
     * 单行文字的墨迹中心在实体本地坐标里的位置（格，x 向右、y 向上，未含实体旋转）。
     *
     * 依据客户端 `DisplayRenderer.TextDisplayRenderer`（26.x 反编译，布局自 1.19.4 起稳定）：
     * `rotate(π,Y)` → `scale(-0.025)` → `translate(1 - W/2, -height)`，其中
     * W = 行宽 = 各字 advance 之和，`height = 行数 × lineHeight − 1`，lineHeight = font.lineHeight + 1 = [LINE_PX]。
     * 字形在行内 x 从 0 起（左对齐时 offset=0；单行居中时 offset 也是 0），y 向下；位图字形的墨迹顶 = `7 - ascent`。
     *
     * 把 rotate/scale/translate 依次作用到墨迹中心 (u0, v0)（u0 = 墨迹宽/2，v0 = 墨迹顶 + 墨迹高/2，均自 0 向右/向下）：
     *   X = 0.025·(1 − W/2 + 墨迹宽/2)
     *   Y = 0.025·(height − v0)          （height = 行数 × LINE_PX − 1；entity 的 +Y 向上）
     * 再乘实体 `Transformation` 的等比 scale（= k·40 的那个 scale），即 X·scale/40、Y·scale/40。
     * 多个同款字符时 W 与墨迹宽同步增长，水平中心不变，所以数字按单字算即可。
     *
     * 渲染器把实体 `Transformation` 的平移设为它的相反数，墨迹中心就落在实体原点（= 槽中心）。
     * 注意 height 末位的 **−1**：早期实现漏掉它（把 height 当成 行数×LINE_PX=10），竖向多平移 1px，
     * 因边框与数字 scale 不同被放大成肉眼可见的「数字偏上」，这里补回。
     */
    fun inkCenter(
        advancePx: Double,
        inkWidthPx: Double,
        inkTopPx: Double,
        inkHeightPx: Double,
        scale: Float,
        lineCount: Int = 1,
    ): Pair<Double, Double> {
        val k = scale / FONT_PX_PER_BLOCK
        val x = (1.0 - advancePx / 2 + inkWidthPx / 2) * k
        val height = lineCount * LINE_PX - 1.0
        val y = (height - (inkTopPx + inkHeightPx / 2)) * k
        return x to y
    }
}
