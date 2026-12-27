package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreateTheme
import com.linmumua.mucreate.valuebox.ValueBoxBoardMath as B

/**
 * 「分配方法」面板的 ArcMenu 菜单数学（纯函数 + 纯数据，便于单测）。
 *
 * ## 现在是**回退路径**
 *
 * 面板主路径已改为 Paper Dialog（见 [ArmModeDialogMath] / `ArmModeDialogPanel`）。
 * 本文件只在 Dialog 不可用时使用（服务端没有 `showDialog`、构建或下发失败），
 * 但它必须与主路径保持**同等可用**：一旦 Dialog 在某个端上不工作，玩家就只剩这条路径。
 *
 * 复刻原版机械臂世界内数值框（截图）：标题「分配方法」在上，两个金/暗方盘并排（左 = 当前模式、
 * 右 = 下一个模式，盘里是 `AllIcons.I_ARM_*` 刻印字形），中间是模式中文名，底部是一道外发光。
 *
 * 与最初版的三处差异（按用户进服截图逐条改）：
 * 1. **底部提示行整行删除**：原版那行「松开 / 右键 以确认」不再显示，交互反馈改走动作栏；
 * 2. **盘内图案不要了**：`plate_lit` / `plate_dim` 只剩盘体（外框 + 纯色盘面），棋盘格已从
 *    生成脚本 `tools/gen_armmode_menu.py` 里去掉，盘里只留 `AllIcons.I_ARM_*` 字形；
 * 3. **补下方发光**：原版 `ValueBox.render` 会给整块框画 `VALUE_BOX_HOVER_6PX` 外发光
 *    （反编译证据：`ValueBox.outline = AllIcons.VALUE_BOX_HOVER_6PX`，`render` 里
 *    `scale(-2.01)` 后先画 outline 再画内容），截图里就是面板下方那道光。
 *    这里用一张烘好的柔光带 `glow.png` 贴在面板下沿，颜色取 [MuCreateTheme.TITLE]。
 *
 * 画布 / 缩放口径直接沿用调值面板（[B]）：400×160、ppb 42.7、distance 3、0.52 缩放，
 * 进服确认过的参数不再另立一套。
 *
 * 配色全部来自 [MuCreateTheme]（title / value），不再在本文件手写十六进制：
 * ArcMenu 文本色是 `&#RRGGBB`，所以用 [arcMenuColor] 把主题的 `#RRGGBB` 转过去。
 *
 * 交互（ArcMenu 没有按下 / 松开事件，与本项目调值面板同口径）：
 * - 左键点面板 → 切到下一个模式（循环，界面即时刷新，还没写回存档）；
 * - 右键点面板 → 确认，把选中的模式写回机械臂；
 * - ESC / 被别的菜单顶替 → 取消，不改存档。
 *
 * @author linmumua
 */
object ArmModeMath {

    const val LOCAL_ID = "armmode"

    /** 菜单 id 前缀；每玩家 `mucreate:armmode/<uuid>`。 */
    const val APP_ID = "mucreate:armmode"

    // ---------------------------------------------------------------- 画布 / 布局（设计 px，左上原点）

    /** 标题「分配方法」的基线中心 y。 */
    const val TITLE_Y = 10.0

    /** 两个方盘的设计边长。 */
    const val PLATE = 24.0

    /** 左盘左边、右盘右边的设计 x（整体水平居中：画布 400 宽，两盘间隔 5）。 */
    const val LEFT_PLATE_X = 173.5
    const val GAP = 5.0
    const val RIGHT_PLATE_X = LEFT_PLATE_X + PLATE + GAP

    /** 方盘上边。 */
    const val PLATE_Y = 24.0

    /** 模式中文名（两盘下方）中心 y。 */
    const val VALUE_Y = 57.0

    /**
     * 面板下沿的柔光带：上边在设计 y = [GLOW_Y]，高 [GLOW_H]。
     *
     * 原版是 `VALUE_BOX_HOVER_6PX` 描边（6px 外扩一圈），这里等价成「贴着面板下沿的一条渐隐光带」，
     * 视觉上就是用户截图里那块发光。
     */
    const val GLOW_Y = 66.0
    const val GLOW_H = 14.0

    /** 柔光带比面板左右各外扩的设计 px（原版 outline 是 6px 外扩）。 */
    const val GLOW_PAD = 6.0

    /** 文字的设计字号（与调值面板同一套「设计 px × 0.52」口径）。 */
    const val TITLE_SIZE = 9.0
    const val VALUE_SIZE = 9.0

    // ---------------------------------------------------------------- 文案

    const val TITLE_TEXT = "分配方法"

    /**
     * 面板标题色 = 主题 title（黄铜金）。
     *
     * 保留 `COLOR_TITLE` 这个名字是为了让既有调用方 / 测试不必改名，值改为从 [MuCreateTheme] 取。
     */
    val COLOR_TITLE: String get() = arcMenuColor(MuCreateTheme.TITLE)

    /** 模式名颜色 = 主题 value（青绿）。 */
    val COLOR_VALUE: String get() = arcMenuColor(MuCreateTheme.VALUE)

    /** 主题色 `#RRGGBB` → ArcMenu 文本色 `&#RRGGBB`。 */
    fun arcMenuColor(rgb: Int): String = "&" + MuCreateTheme.hex(rgb)

    // ---------------------------------------------------------------- 图片（ArcMenu 索引 arcmenu/images/）

    const val PLATE_LIT = "/armmode/plate_lit.png"
    const val PLATE_DIM = "/armmode/plate_dim.png"

    /** 面板下沿柔光带（由 tools/gen_armmode_menu.py 烘焙，色相取 [MuCreateTheme.TITLE]）。 */
    const val GLOW = "/armmode/glow.png"

    /** 字形字体（ArcMenu 把 images 目录图片索引成 `arcmenu:images` 字形）。 */
    const val GLYPH_FONT = "arcmenu:images"

    // ---------------------------------------------------------------- 节点 id / 会话 META

    const val NODE_CUR_GLYPH = "icon-current"
    const val NODE_NEXT_GLYPH = "icon-next"
    const val NODE_VALUE = "value"

    const val META_CUR = "mucreate_am_cur"
    const val META_NEXT = "mucreate_am_next"
    const val META_NAME = "mucreate_am_name"

    /** 整块面板的点击区域 id。 */
    const val REGION_ID = "panel"

    /** 打开面板那一次右键会被菜单当成点击收到 → 打开后这段时间内的点击一律忽略。 */
    const val OPEN_CLICK_GUARD_MS = 250L

    // ---------------------------------------------------------------- 交互判定（纯函数）

    /** 面板上的一次点击该做什么。 */
    enum class Click {
        /** 左键：切到下一个模式（仅改预览，不写回）。 */
        NEXT,

        /** 右键：确认，写回存档并关闭。 */
        CONFIRM,

        /** 其它／开屏那一下：忽略。 */
        IGNORE,
    }

    /**
     * 判定一次点击。
     *
     * @param left 是否左键
     * @param right 是否右键
     * @param sinceOpenMillis 距打开面板的毫秒数（用于吃掉开屏那次右键）
     */
    fun classifyClick(left: Boolean, right: Boolean, sinceOpenMillis: Long): Click = when {
        sinceOpenMillis < OPEN_CLICK_GUARD_MS -> Click.IGNORE
        right -> Click.CONFIRM
        left -> Click.NEXT
        else -> Click.IGNORE
    }

    /** 左键点击后的预览模式（确认前只改界面）。 */
    fun previewAfterClick(current: ArmMode): ArmMode = current.next()

    /** 面板底部提示里的模式名（写进 [META_NAME]，界面直接用）。 */
    fun labelOf(mode: ArmMode): String = mode.label

    // ---------------------------------------------------------------- 菜单文档

    private fun offset(x: Double, y: Double, z: Double) = linkedMapOf("x" to x, "y" to y, "z" to z)

    /** 设计中心 x → 画布 x。 */
    fun cx(designCx: Double): Double = (designCx - B.CANVAS_W / 2.0) * B.SCALE

    /** 设计中心 y → 画布 y（设计坐标 y 向下，画布 y 向上）。 */
    fun cy(designCy: Double): Double = (B.CANVAS_H / 2.0 - designCy) * B.SCALE

    /**
     * 文本节点的 y：ArcMenu 的 `text.offset.y` 约等于文字**基线**，且字形墨迹各不相同。
     * 这里沿用调值面板进服量出来的口径（[B] 那套：CJK 0.5125、拉丁 0.59 的墨迹系数）。
     */
    fun textY(designCy: Double, designSize: Double, cjk: Boolean): Double {
        val k = if (cjk) 0.5125 else 0.59
        return (B.CANVAS_H / 2.0 - (designCy + k * designSize)) * B.SCALE
    }

    /** 图片节点：设计左上 + 边长 → 画布中心偏移。 */
    fun imageNode(source: String, designX: Double, designY: Double, designW: Double, designH: Double, z: Double): Map<String, Any> =
        linkedMapOf(
            "type" to "image",
            "source" to source,
            "width" to designW * B.SCALE,
            "height" to designH * B.SCALE,
            "offset" to offset(cx(designX + designW / 2.0), cy(designY + designH / 2.0), z),
        )

    /** 普通文本节点（居中）。 */
    fun textNode(content: String, designCx: Double, designCy: Double, designSize: Double, z: Double): Map<String, Any> =
        linkedMapOf(
            "type" to "text",
            "content" to content,
            "size" to designSize * B.SCALE,
            "alignment" to "center",
            "line-width" to 400,
            "offset" to offset(cx(designCx), textY(designCy, designSize, cjk = true), z),
        )

    /** 字形文本节点：`content` 由会话 META 解析成 ArcMenu 字形字符（图片未索引时为空串 = 不显示）。 */
    fun glyphNode(meta: String, designCx: Double, designCy: Double, designSize: Double, z: Double): Map<String, Any> =
        linkedMapOf(
            "type" to "text",
            "content" to "{meta:$meta}",
            "font" to GLYPH_FONT,
            "size" to designSize * B.SCALE,
            "alignment" to "center",
            "line-width" to 400,
            "offset" to offset(cx(designCx), textY(designCy, designSize, cjk = false), z),
        )

    /**
     * 前端节点表：面板柔光 + 两块方盘（亮 / 暗）+ 两个模式字形 + 标题 + 模式名。
     *
     * 底部提示行已按用户要求整行删除；面板下方改由 [GLOW] 柔光带承担「这块框正被注视」的视觉。
     *
     * 与调值面板同口径：菜单定义与具体模式无关，模式字形 / 名称都走 `{meta:...}`，
     * 切换模式只改 META + `api.refresh`，不重建菜单（不会闪）。
     */
    fun buildFrontend(): Map<String, Any> {
        val front = LinkedHashMap<String, Any>()
        // 柔光带垫在最底层（z 比两块盘更靠后），只从面板下沿透出来
        front["glow"] = imageNode(
            GLOW,
            LEFT_PLATE_X - GLOW_PAD,
            GLOW_Y,
            RIGHT_PLATE_X + PLATE + GLOW_PAD - (LEFT_PLATE_X - GLOW_PAD),
            GLOW_H,
            -2.0,
        )
        // 当前模式：亮金盘；下一个模式：暗盘（原版数值框的「当前项 / 下一项」对比）
        front["plate-current"] = imageNode(PLATE_LIT, LEFT_PLATE_X, PLATE_Y, PLATE, PLATE, -1.0)
        front["plate-next"] = imageNode(PLATE_DIM, RIGHT_PLATE_X, PLATE_Y, PLATE, PLATE, -1.0)
        // 盘内刻印字形（字号略小于盘，留出边框）
        front[NODE_CUR_GLYPH] = glyphNode(META_CUR, LEFT_PLATE_X + PLATE / 2.0, PLATE_Y + PLATE / 2.0, PLATE * 0.62, 1.0)
        front[NODE_NEXT_GLYPH] = glyphNode(META_NEXT, RIGHT_PLATE_X + PLATE / 2.0, PLATE_Y + PLATE / 2.0, PLATE * 0.62, 1.0)
        // 文字：标题 / 当前模式名
        front["title"] = textNode(COLOR_TITLE + TITLE_TEXT, B.CANVAS_W / 2.0, TITLE_Y, TITLE_SIZE, 2.0)
        front[NODE_VALUE] = textNode(COLOR_VALUE + "{meta:$META_NAME}", B.CANVAS_W / 2.0, VALUE_Y, VALUE_SIZE, 2.0)
        return front
    }

    /** 后端：整块面板一个点击区域（左键切换 / 右键确认都从这一块收）。 */
    fun buildBackend(): Map<String, Any> {
        val l = LEFT_PLATE_X - 20.0
        val t = TITLE_Y - 12.0
        val w = RIGHT_PLATE_X + PLATE + 20.0 - l
        // 下边界取柔光带上沿：提示行删掉后，点击区不再往空处延伸
        val h = GLOW_Y - t
        val region = linkedMapOf<String, Any>(
            "x" to cx(l + w / 2.0),
            "y" to cy(t + h / 2.0),
            "width" to w * B.SCALE,
            "height" to h * B.SCALE,
        )
        return linkedMapOf(REGION_ID to region)
    }

    /** 画布段（与调值面板一致）。 */
    fun canvas(): Map<String, Any> = linkedMapOf(
        "width" to B.CANVAS_W,
        "height" to B.CANVAS_H,
        "pixels-per-block" to B.PIXELS_PER_BLOCK,
        "distance" to B.DISTANCE,
        "depth-mode" to "layered",
    )

    /** 完整菜单文档（纯数据）。 */
    fun buildMenuDoc(): Map<String, Any> = linkedMapOf(
        "schema-version" to 1,
        "id" to LOCAL_ID,
        "permission" to "",
        "main-menu" to false,
        "canvas" to canvas(),
        "frontend" to buildFrontend(),
        "backend" to buildBackend(),
    )

    /** 动画文档（最小可用，同调值面板）。 */
    fun buildAnimationsDoc(): Map<String, Any> {
        fun trans() = linkedMapOf(
            "duration" to 1,
            "easing" to "linear",
            "offset" to offset(0.0, 0.0, 0.0),
            "scale" to linkedMapOf("x" to 1.0, "y" to 1.0),
        )
        return linkedMapOf(
            "schema-version" to 1,
            "transitions" to linkedMapOf("am" to linkedMapOf("enter" to trans(), "exit" to trans())),
            "tracks" to emptyMap<String, Any>(),
            "menus" to linkedMapOf(LOCAL_ID to linkedMapOf("tracks" to emptyList<String>(), "transition" to "am")),
        )
    }
}
