package com.linmumua.mucreate.hud

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import kotlin.math.max

/**
 * 着色器悬停 HUD 的服务端编码（纯函数，与 `text.vsh` 的 mucreate_hud_main 逐位对应）。
 *
 * 载体：每行一条 BossBar 标题。字形颜色即数据：
 * - R = [MARKER]（254）：魔数，着色器只认这个值；
 * - G = `kind<<6 | row<<3 | arg`：kind 0 文字 / 1 背景 / 2 边框 / 3 位图图片；row 行号
 *   （背景/边框存总行数-1）；arg 文字的调色板序号，或边框的边序号（0 上 / 1 下 / 2 左 / 3 右）；
 * - B = 半宽（GUI 像素）：文字为本行宽度/2（还原居中排版的行首），背景/边框为内容宽度/2。
 *
 * 位图图片字形（kind 3，护目镜 / 转速 / 应力 / 正常 / 过载图标）走 `create:hoverpanel` 字体，
 * 着色器把它按"白色不着色"处理（`Color=vec4(1,1,1,a)` 乘贴图），从而保留贴图本身的颜色。
 *
 * 真实颜色不随包传输，而是取着色器里的 [PALETTE]：MiniMessage 里的颜色按 RGB 距离映射到最近一档。
 *
 * @author linmumua
 */
object HudEncoding {

    const val MARKER = 254
    const val KIND_TEXT = 0
    const val KIND_BACKGROUND = 1
    const val KIND_BORDER = 2

    /** 位图图片字形（护目镜 / 转速 / 应力 / 正常 / 过载图标）。着色器保留其贴图颜色。 */
    const val KIND_IMAGE = 3

    /** 着色器的行数上限（row 只有 3 位）。 */
    const val MAX_ROWS = 8

    /** 背景 / 边框使用的整块字形。 */
    const val BLOCK_CHAR = "\u2588"

    /** 与 text.vsh 的 MC_HUD_PALETTE 逐项一致（RGB 0xRRGGBB）。 */
    val PALETTE: IntArray = intArrayOf(
        0xFFFFFF, // 0 白
        0xAAAAAA, // 1 灰
        0x555555, // 2 深灰
        0xE8B464, // 3 标题金
        0x8FE3D2, // 4 转速青
        0x4FC3F7, // 5 应力蓝
        0xFF5555, // 6 过载红
        0x55FF55, // 7 正常绿
    )

    /** G 通道：`kind<<6 | row<<3 | arg`。越界直接抛错（编码错位会把字画到别处，宁可早失败）。 */
    fun green(kind: Int, row: Int, arg: Int): Int {
        require(kind in 0..3) { "kind 越界: $kind" }
        require(row in 0 until MAX_ROWS) { "row 越界: $row" }
        require(arg in 0..7) { "arg 越界: $arg" }
        return (kind shl 6) or (row shl 3) or arg
    }

    /** 着色器侧的解码（单测用来确认往返一致）。 */
    fun decode(green: Int): Triple<Int, Int, Int> = Triple(green shr 6, (green shr 3) and 7, green and 7)

    fun markerColor(kind: Int, row: Int, arg: Int, halfWidth: Int): TextColor =
        TextColor.color(MARKER, green(kind, row, arg), halfWidth.coerceIn(0, 255))

    /** 按 RGB 欧氏距离取最近的调色板序号；无颜色视为白。 */
    fun paletteIndex(color: TextColor?): Int {
        val rgb = color?.value() ?: return 0
        var best = 0
        var bestD = Long.MAX_VALUE
        for ((i, p) in PALETTE.withIndex()) {
            val dr = ((rgb shr 16) and 0xFF) - ((p shr 16) and 0xFF)
            val dg = ((rgb shr 8) and 0xFF) - ((p shr 8) and 0xFF)
            val db = (rgb and 0xFF) - (p and 0xFF)
            val d = (dr * dr + dg * dg + db * db).toLong()
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    // ------------------------------------------------------------------ 宽度估算

    /** 原版默认字体 ASCII 的前进量（墨水宽 + 1）；未列出的 ASCII 一律 6。 */
    private val ASCII_ADVANCE: Map<Char, Int> = mapOf(
        ' ' to 4, '!' to 2, '"' to 4, '\'' to 2, '(' to 4, ')' to 4, '*' to 4,
        ',' to 2, '.' to 2, ':' to 2, ';' to 2, '<' to 5, '>' to 5, '@' to 7,
        'I' to 4, '[' to 4, ']' to 4, '`' to 3, 'f' to 5, 'i' to 2, 'k' to 5,
        'l' to 3, 't' to 4, '{' to 4, '|' to 2, '}' to 4, '~' to 7,
    )

    /**
     * 单字符前进量（GUI 像素）。位图图标查 [TexturePanelLayout.iconAdvance]（各图标墨宽不同）；
     * ASCII 查原版表；CJK / 全角 / 符号走 unifont，按 9 估算
     * （unihex 会裁掉空白列，真实值在 8~9，估大 1 像素只会让边框略宽，不会压字）。
     */
    fun advance(ch: Char): Int = when {
        TexturePanelLayout.ICON_CODEPOINTS.contains(ch) -> TexturePanelLayout.iconAdvance(ch)
        ch.code < 0x80 -> ASCII_ADVANCE[ch] ?: 6
        ch.code < 0x2000 -> 6
        else -> 9
    }

    /** 一段文字的宽度；粗体每字形 +1（原版粗体是偏移 1 像素再画一遍）。 */
    fun width(text: String, bold: Boolean = false): Int =
        text.sumOf { advance(it) + if (bold) 1 else 0 }

    // ------------------------------------------------------------------ 排版

    /** 一段同色同粗细的文字；[image] 为 true 时是位图图标段（走 hoverpanel 字体、白色不着色）。 */
    data class Segment(val text: String, val palette: Int, val bold: Boolean, val image: Boolean = false)

    data class Row(val segments: List<Segment>) {
        val width: Int get() = segments.sumOf { width(it.text, it.bold) }
    }

    /**
     * 把一段（可能含 `\n` 的）Component 拆成行与段，颜色映射到调色板。
     * 只展开 [TextComponent]；其它类型（翻译键等）面板里不会出现，直接忽略。超出 [MAX_ROWS] 的行截掉。
     */
    fun rowsOf(component: Component): List<Row> {
        val rows = ArrayList<MutableList<Segment>>()
        rows.add(ArrayList())
        fun walk(c: Component, color: TextColor?, bold: Boolean) {
            val col = c.color() ?: color
            val b = when (c.decoration(TextDecoration.BOLD)) {
                TextDecoration.State.TRUE -> true
                TextDecoration.State.FALSE -> false
                else -> bold
            }
            if (c is TextComponent) {
                val parts = c.content().split('\n')
                for ((i, part) in parts.withIndex()) {
                    if (i > 0) rows.add(ArrayList())
                    appendSegments(rows.last(), part, paletteIndex(col), b)
                }
            }
            for (child in c.children()) walk(child, col, b)
        }
        walk(component, null, false)
        return rows.take(MAX_ROWS).map { Row(it) }
    }

    /**
     * 把一段文本按「位图图标码点 vs 普通文字」拆成段：图标码点（[TexturePanelLayout.ICON_CODEPOINTS]）
     * 生成图片段（kind 3、白色不着色），其余生成文字段（按 [palette] 调色）。相邻同类字符合并成一段。
     */
    private fun appendSegments(target: MutableList<Segment>, part: String, palette: Int, bold: Boolean) {
        var i = 0
        val n = part.length
        while (i < n) {
            val isIcon = TexturePanelLayout.ICON_CODEPOINTS.contains(part[i])
            var j = i
            while (j < n && TexturePanelLayout.ICON_CODEPOINTS.contains(part[j]) == isIcon) j++
            val text = part.substring(i, j)
            target.add(if (isIcon) Segment(text, 0, false, image = true) else Segment(text, palette, bold))
            i = j
        }
    }

    /** 第 0 行开头的背景 + 四条边框字形数。 */
    const val FRAME_GLYPHS = 5

    /** 背景 / 边框字形在第 0 行里占用的前进量（按 [advance] 估算）。 */
    val FRAME_ADVANCE: Int get() = FRAME_GLYPHS * advance(BLOCK_CHAR[0])

    /** 一条 BossBar 标题及其编码用的半宽（单测核对排版口径）。 */
    data class Title(val component: Component, val textHalf: Int, val paddingSpaces: Int)

    /**
     * 第 0 行的「行首半宽」：原版 x = gw/2 - 总宽/2，文字从 x + 边框前进量 开始，
     * 着色器按 lineLeft = gw/2 - B 还原，所以 B = 总宽/2 - 边框前进量。
     * B 不能为负（B 通道无符号），总宽不够时在行尾补空格（空格没有四边形，不影响画面）。
     *
     * @return (B, 补的空格数)
     */
    fun firstRowHalf(textWidth: Int): Pair<Int, Int> {
        val frame = FRAME_ADVANCE
        var total = textWidth + frame
        var spaces = 0
        while (total / 2 < frame) {
            total += advance(' ')
            spaces++
        }
        return (total / 2 - frame) to spaces
    }

    /**
     * 生成全部 BossBar 标题：每行一条；背景与四条边框放在**第 0 行开头**。
     *
     * 为什么不单独占一条：原版只画到屏幕高度 1/3 为止的 BossBar，多一条就可能少一行字。
     * 为什么放开头：同一条字符串里先画的字形在下面，背景必须先于文字。
     * 背景/边框的 x 由着色器直接拉到面板四角，与字形原位置无关；
     * 它们的前进量只影响第 0 行文字的行首，已由 [firstRowHalf] 抵消。
     */
    fun titles(rows: List<Row>): List<Title> {
        if (rows.isEmpty()) return emptyList()
        val last = rows.size - 1
        val contentHalf = ((rows.maxOf { it.width } + 1) / 2).coerceAtMost(255)
        val out = ArrayList<Title>(rows.size)
        for ((r, row) in rows.withIndex()) {
            val line = Component.text()
            val half: Int
            var spaces = 0
            if (r == 0) {
                line.append(block(markerColor(KIND_BACKGROUND, last, 0, contentHalf)))
                for (edge in 0..3) line.append(block(markerColor(KIND_BORDER, last, edge, contentHalf)))
                val (b, pad) = firstRowHalf(row.width)
                half = b
                spaces = pad
            } else {
                // 原版 BossBar 标题 x = guiWidth/2 - width/2（整数除法），半宽必须与之同口径
                half = row.width / 2
            }
            for (seg in row.segments) {
                line.append(styleSegment(seg, r, half))
            }
            if (spaces > 0) line.append(Component.text(" ".repeat(spaces)).color(NamedTextColor.WHITE))
            out += Title(line.build(), half, spaces)
        }
        return out
    }

    /**
     * 把一段 [Segment] 做成带标记色的 Component：文字段用调色板色（kind 0），
     * 图片段套 `create:hoverpanel` 字体并按 kind 3（白色不着色，保留贴图颜色）编码。
     * 两种段都必须关阴影（阴影是另一次绘制，颜色被打折后 R 不再是 254，着色器不会搬走它，会露出残影）。
     */
    private fun styleSegment(seg: Segment, row: Int, half: Int): Component =
        if (seg.image) {
            noShadow(seg.text)
                .color(markerColor(KIND_IMAGE, row, 0, half))
                .decoration(TextDecoration.BOLD, false)
                .decoration(TextDecoration.ITALIC, false)
                .font(Key.key(TexturePanelLayout.FONT_NAMESPACE, TexturePanelLayout.FONT_PATH))
        } else {
            noShadow(seg.text)
                .color(markerColor(KIND_TEXT, row, seg.palette, half))
                .decoration(TextDecoration.BOLD, seg.bold)
                .decoration(TextDecoration.ITALIC, false)
        }

    private fun block(color: TextColor): Component =
        noShadow(BLOCK_CHAR).color(color)
            .decoration(TextDecoration.BOLD, false)
            .decoration(TextDecoration.ITALIC, false)

    /**
     * 关阴影的文字。用 MiniMessage 的 `<!shadow>` 而不是 `Component.shadowColor(...)`：
     * 编译期 classpath 上的 Adventure 版本不带该方法（运行期 Paper 26.x 支持 `<!shadow>`）。
     * 阴影必须关：阴影是另一次绘制，颜色 = 主色 × 0.25，R 不再是 254，着色器不会搬走它。
     */
    private fun noShadow(text: String): Component =
        net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
            .deserialize("<!shadow>" + net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().escapeTags(text))

    /** 未命中时用的空标题（保留以免调用方自己造 Component）。 */
    val EMPTY: Component = Component.empty().color(NamedTextColor.WHITE)

    /** 着色器里背景/边框的半宽上限；内容宽于 510 像素会被截断，这里留给调用方判断。 */
    fun fits(rows: List<Row>): Boolean = rows.isEmpty() || max(0, rows.maxOf { it.width }) <= 510
}
