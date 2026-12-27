package com.linmumua.mucreate.hud

import kotlin.math.abs

/**
 * 贴图悬停面板（`hover.mode: texture`）的**纯布局层**：不读 PNG、不碰 Bukkit、不造 Component，
 * 只把「内容宽度」换算成「背景段数 / 面板像素宽 / 每行的负空格与补白索引」，以及把像素偏移
 * 拆成一组自定义 `space` provider 字形。
 *
 * ## 与资源包的契约
 * 资源包 `assets/create/font/hoverpanel.json` 里定义了本面板用到的全部字形：
 * - 四档背景分段条（顶行 / 中行 / 底行 / 单行），每档是一张 `[左端, 中段, 右端]` 三联图，
 *   中段可平铺；每格前进量（advance）都是 [CAP_ADV] / [MID_ADV]（= 9）。
 * - 四个正文图标（转速 / 应力 / 正常 / 过载）与一个标题前缀图标（护目镜），前进量见 [iconAdvance]。
 * - 一组 `space` provider 负空格字形（本文件的 [offsetChars] 把它们拼成任意像素偏移）。
 *
 * 这里所有码位、前进量都写成常量，`FontAssetTest` 会解析同名 JSON/PNG 逐条比对，任何一侧被
 * 改动而另一侧没跟上都会被测试抓住。
 *
 * ## 为什么行数是「一条 BossBar 一行」
 * MUZ 的连续 HUD 把多行塞进**同一条** BossBar，靠每个字形不同的 ascent 把行「沉」到基线下方。
 * 那套只在「行内全是位图字形、没有运行时文字」时成立；本面板每行要画的是动态中文文字（转速 /
 * 应力标签、部件名），中文走原版 unifont，而 unifont provider 没有 ascent 字段、无法逐行下沉。
 * 因此这里改成**每个文字行 = 一条透明 BossBar**（与本项目既有 [HudShaderRenderer] 的多条 BossBar
 * 结构一致）：原版把多条 BossBar 自上而下堆叠，多个等宽的背景分段条自然拼成一整块面板。
 * 代价是面板只能出现在屏幕顶部的 BossBar 区域（准心附近无法到达）——这是无着色器方案的硬限制。
 *
 * @author linmumua
 */
object TexturePanelLayout {

    // ------------------------------------------------------------------ 资源契约常量

    /** 面板字体（`create:hoverpanel`）。 */
    const val FONT_NAMESPACE = "create"
    const val FONT_PATH = "hoverpanel"

    /** 背景分段条每格前进量（= 图宽 8 + 1）。单位：GUI 像素。 */
    const val CAP_ADV = 9
    const val MID_ADV = 9

    /** 内容两侧留白（像素），再向上取整到整段。 */
    const val INNER_PAD = 6

    /** 面板最多渲染的行数（背景段数/行数太多会超出 BossBar 区域）。 */
    const val MAX_ROWS = 8

    /** 背景分段条的四种纵向档位。 */
    enum class StripTier { TOP, MIDDLE, BOTTOM, ONLY }

    /**
     * 每档三联图的码位：`左端 / 中段 / 右端`。数值必须与 `hoverpanel.json` 完全一致。
     */
    val STRIP_CODEPOINTS: Map<StripTier, Triple<Char, Char, Char>> = mapOf(
        StripTier.TOP to Triple('\uE300', '\uE301', '\uE302'),
        StripTier.MIDDLE to Triple('\uE303', '\uE304', '\uE305'),
        StripTier.BOTTOM to Triple('\uE306', '\uE307', '\uE308'),
        StripTier.ONLY to Triple('\uE309', '\uE30A', '\uE30B'),
    )

    const val ICON_RPM: Char = '\uE310'
    const val ICON_STRESS: Char = '\uE311'
    const val ICON_OK: Char = '\uE312'
    const val ICON_OVERLOAD: Char = '\uE313'

    /**
     * 工程师护目镜图标（位图字形）：用于标题行「动力学状态：」的前缀，替换原来的齿轮 `⚙`。
     *
     * 位图字形在 `hover.mode: texture` 与 `hover.mode: shader` 下都能显示：
     * - texture：作为 leadingIcon 排进面板字体段；
     * - shader：由 [HudEncoding] 识别为图片段（kind 3），text.vsh 按"白色不着色"乘贴图保留原贴图颜色。
     */
    const val ICON_GOGGLES: Char = '\uE314'

    /**
     * 全部走位图字形的图标码位。着色器模式据此把字形识别为图片段（kind 3），
     * 而不是按文字调色板着色（那样会把图片染成单色）。
     */
    val ICON_CODEPOINTS: Set<Char> = setOf(ICON_RPM, ICON_STRESS, ICON_OK, ICON_OVERLOAD, ICON_GOGGLES)

    /** 图标前进量（= 实际墨宽 + 1，随图标图不同而不同）。 */
    private val ICON_ADVANCE: Map<Char, Int> = mapOf(
        ICON_RPM to 8,
        ICON_STRESS to 6,
        ICON_OK to 8,
        ICON_OVERLOAD to 9,
        ICON_GOGGLES to 9,
    )

    fun iconAdvance(icon: Char): Int = ICON_ADVANCE.getValue(icon)

    /**
     * `space` provider 的阶梯字形：值 ↔ 码位。正负各一档，覆盖 1~64 的任意整数。
     * 必须与 `hoverpanel.json` 的 `space.advances` 完全一致。
     */
    val SPACE_LADDER: Map<Char, Int> = mapOf(
        '\uE320' to -64, '\uE321' to -32, '\uE322' to -16, '\uE323' to -8,
        '\uE324' to -4, '\uE325' to -2, '\uE326' to -1,
        '\uE327' to 1, '\uE328' to 2, '\uE329' to 4, '\uE32A' to 8,
        '\uE32B' to 16, '\uE32C' to 32, '\uE32D' to 64,
    )

    private val VALUE_TO_CHAR: Map<Int, Char> = SPACE_LADDER.entries.associate { it.value to it.key }

    // ------------------------------------------------------------------ 偏移编码

    /**
     * 把像素偏移拆成一段 `space` 字形（尽量少用字形）。正数右移、负数左移、0 返回空串。
     * 用贪心：每次取「符号相同、绝对值不超过剩余量」的最大档，必有 1 兜底，因此一定整除到 0。
     */
    fun offsetChars(pixels: Int): String {
        if (pixels == 0) return ""
        val sb = StringBuilder()
        var rem = pixels
        while (rem > 0) {
            val step = POSITIVE_STEPS.first { it <= rem }
            sb.append(VALUE_TO_CHAR.getValue(step))
            rem -= step
        }
        while (rem < 0) {
            val step = NEGATIVE_STEPS.first { it >= rem }
            sb.append(VALUE_TO_CHAR.getValue(step))
            rem -= step
        }
        return sb.toString()
    }

    private val POSITIVE_STEPS = listOf(64, 32, 16, 8, 4, 2, 1)
    private val NEGATIVE_STEPS = listOf(-64, -32, -16, -8, -4, -2, -1)

    /** 单个 `space` 字形的像素前进量；不是阶梯字符返回 null。 */
    fun spaceAdvance(ch: Char): Int? = SPACE_LADDER[ch]

    /** 一段偏移字符的总前进量（单测核对用）。 */
    fun offsetTotal(chars: String): Int = chars.sumOf { spaceAdvance(it) ?: 0 }

    // ------------------------------------------------------------------ 宽度估算（默认字体）

    /** 原版默认字体 ASCII 的前进量（墨宽 + 1），与 [HudEncoding] 同口径。 */
    private val ASCII_ADVANCE: Map<Char, Int> = mapOf(
        ' ' to 4, '!' to 2, '"' to 4, '\'' to 2, '(' to 4, ')' to 4, '*' to 4,
        ',' to 2, '.' to 2, ':' to 2, ';' to 2, '<' to 5, '>' to 5, '@' to 7,
        'I' to 4, '[' to 4, ']' to 4, '`' to 3, 'f' to 5, 'i' to 2, 'k' to 5,
        'l' to 3, 't' to 4, '{' to 4, '|' to 2, '}' to 4, '~' to 7,
    )

    /**
     * 单字符前进量（GUI 像素）。ASCII 查原版表；CJK / 全角 / 符号走 unifont，按 9 估算
     * （unihex 裁空白列后真实值 8~9，估大 1 像素只让边框略宽、不压字，参照 MUZ HotbarFontMetrics）。
     */
    fun advance(ch: Char): Int = when {
        ch.code < 0x80 -> ASCII_ADVANCE[ch] ?: 6
        ch.code < 0x2000 -> 6
        else -> 9
    }

    /** 一段纯文本（已剥掉 MiniMessage 标签）的宽度；粗体每字形 +1。 */
    fun textWidth(plain: String, bold: Boolean = false): Int =
        plain.sumOf { advance(it) + if (bold) 1 else 0 }

    // ------------------------------------------------------------------ 几何：宽度 → 段数

    private fun ceilDiv(a: Int, b: Int): Int = if (a <= 0) 0 else (a + b - 1) / b

    /** 内容宽度 → 需要的「中段」平铺块数（左/右端另算）。 */
    fun middleCount(maxContentWidth: Int, innerPad: Int = INNER_PAD): Int {
        val need = maxContentWidth + 2 * innerPad
        return ceilDiv(need - 2 * CAP_ADV, MID_ADV).coerceAtLeast(0)
    }

    /** 由中段块数算出整条面板像素宽（= 左右端 + n 个中段）。 */
    fun panelWidth(middleTiles: Int): Int = 2 * CAP_ADV + middleTiles * MID_ADV

    /** 行号 → 背景纵向档位（首行圆顶、末行圆底、中间平接、单行四角皆圆）。 */
    fun tier(index: Int, count: Int): StripTier = when {
        count <= 1 -> StripTier.ONLY
        index <= 0 -> StripTier.TOP
        index >= count - 1 -> StripTier.BOTTOM
        else -> StripTier.MIDDLE
    }

    // ------------------------------------------------------------------ 行输入与计划

    /**
     * 一行的输入：默认字体渲染的正文（[textMini]，已是完整 MiniMessage 行）+ 其纯文本宽度
     * [textWidth]（由调用方用 [textWidth] 对剥离标签后的文本算好），以及可选的前后图标。
     */
    data class RowInput(
        val textMini: String,
        val textWidth: Int,
        val leadingIcon: Char? = null,
        val trailingIcon: Char? = null,
    ) {
        val leadingAdvance: Int get() = leadingIcon?.let { iconAdvance(it) } ?: 0
        val trailingAdvance: Int get() = trailingIcon?.let { iconAdvance(it) } ?: 0
        val contentWidth: Int get() = leadingAdvance + textWidth + trailingAdvance
    }

    /**
     * 构造「动力学状态」标题行：把护目镜位图字形 [ICON_GOGGLES] 作为**前置图标**（渲染在
     * `create:hoverpanel` 字体段内，才能命中位图字形），正文只留「动力学状态：」+ caption，
     * 不再携带齿轮 `⚙`。转速 / 应力 / 正常 / 过载等其它行的前缀图标不受影响。
     *
     * @param textMini  已填好 `{title}` / `{caption}` 的标题行 MiniMessage（`{icon}` 置空）。
     * @param textWidth 该行纯文本宽度（由调用方用 [textWidth] 算好）。
     */
    fun headerRow(textMini: String, textWidth: Int): RowInput =
        RowInput(textMini, textWidth, ICON_GOGGLES, null)

    /**
     * 一行的排版计划：用哪档背景、平铺几块中段、回到行首的负偏移量（= -panelWidth）、
     * 内容左侧居中补白、右侧补齐到面板宽。
     */
    data class RowPlan(
        val tier: StripTier,
        val middleTiles: Int,
        val returnOffset: Int,
        val leadingPad: Int,
        val trailingPad: Int,
        val contentWidth: Int,
        val panelWidth: Int,
    )

    /** 由整批行算出一个统一的排版计划列表（所有行同宽、同中段数，保证多条 BossBar 对齐）。 */
    fun planRows(rows: List<RowInput>): List<RowPlan> {
        if (rows.isEmpty()) return emptyList()
        val maxContent = rows.maxOf { it.contentWidth }
        val tiles = middleCount(maxContent)
        val width = panelWidth(tiles)
        return rows.mapIndexed { index, row ->
            val leading = ((width - row.contentWidth) / 2).coerceAtLeast(0)
            val trailing = (width - row.contentWidth - leading).coerceAtLeast(0)
            RowPlan(
                tier = tier(index, rows.size),
                middleTiles = tiles,
                returnOffset = -width,
                leadingPad = leading,
                trailingPad = trailing,
                contentWidth = row.contentWidth,
                panelWidth = width,
            )
        }
    }

    // ------------------------------------------------------------------ 组装（纯字符串，便于单测）

    /**
     * 把一次面板渲染组装成「每条 BossBar 一个 MiniMessage 字符串」。
     *
     * 每行结构（都在 `<!shadow>` 下，禁用阴影，否则位图字形会被叠一层暗影）：
     * `背景三联图(左+中×n+右)` → `负偏移 -panelWidth` 回到行首 → 左侧补白 → 前置图标 →
     * `正文`(默认字体) → 后置图标 → 右侧补白。整行净前进量恰好 = panelWidth，原版按 panelWidth
     * 居中，多条等宽 BossBar 因此左右对齐成一整块面板。
     *
     * @param offsetX 整块面板的水平偏移（正右负左，像素），通过「前/后各加 2×|offsetX| 的补白」
     *   把整条标题的居中盒撑偏，从而让面板整体平移（原版 BossBar 恒居中，只能这样挪）。
     */
    fun composeRows(rows: List<RowInput>, offsetX: Int = 0): List<String> {
        val plans = planRows(rows)
        return rows.zip(plans).map { (row, plan) -> composeRow(row, plan, offsetX) }
    }

    private fun composeRow(row: RowInput, plan: RowPlan, offsetX: Int): String {
        val (l, m, r) = STRIP_CODEPOINTS.getValue(plan.tier)
        val sb = StringBuilder()
        sb.append("<!shadow>")
        // 全局水平偏移：整块面板往右 → 行首前置 2*offsetX 正补白；往左 → 行尾追加 2*|offsetX|。
        // 前置补白不画东西，只把整条标题的居中盒撑宽，使面板整体平移 offsetX。
        if (offsetX > 0) sb.append(fontWrapper(offsetChars(2 * offsetX)))
        sb.append("<font:").append(fontKey()).append('>')
        sb.append(l)
        repeat(plan.middleTiles) { sb.append(m) }
        sb.append(r)
        sb.append(offsetChars(plan.returnOffset)) // 回到行首
        if (plan.leadingPad > 0) sb.append(offsetChars(plan.leadingPad))
        row.leadingIcon?.let { sb.append(it) }
        sb.append("</font>")
        sb.append(row.textMini)
        sb.append("<font:").append(fontKey()).append('>')
        row.trailingIcon?.let { sb.append(it) }
        if (plan.trailingPad > 0) sb.append(offsetChars(plan.trailingPad))
        sb.append("</font>")
        if (offsetX < 0) sb.append(fontWrapper(offsetChars(-2 * offsetX)))
        return sb.toString()
    }

    private fun fontWrapper(chars: String): String =
        if (chars.isEmpty()) "" else "<font:${fontKey()}>$chars</font>"

    fun fontKey(): String = "$FONT_NAMESPACE:$FONT_PATH"

    /** 面板总宽的一个便捷入口（单测/渲染器核对宽度用）。 */
    fun widthFor(maxContentWidth: Int): Int = panelWidth(middleCount(maxContentWidth))

    /** 负空格绝对值总和（单测核对「回到行首」的偏移恰好等于面板宽）。 */
    fun negativeSpaceTotal(plan: RowPlan): Int = abs(offsetTotal(offsetChars(plan.returnOffset)))
}
