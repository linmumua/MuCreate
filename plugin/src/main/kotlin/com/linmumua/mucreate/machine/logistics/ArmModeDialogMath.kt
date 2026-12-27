package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreateTheme
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component

/**
 * 机械臂「分配方法」**Paper Dialog** 面板的纯数据 / 纯函数（不碰 Bukkit 类型，可直接单测）。
 *
 * ## 为什么从 ArcMenu 换成 Dialog
 *
 * 用户要求「机械臂也用 dialog」。ArcMenu 那套是**世界内画布**（把面板钉在世界坐标上再画 image 节点），
 * Dialog 是**真正的 GUI 窗口**，不跟随视角、不受区块加载影响，也不需要切 MOUSE 指针模式。
 *
 * ## 贴图怎么落地（沿用现在这套，不重画）
 *
 * Dialog 的 body 只有「纯文本」与「物品」两种，**没有图片节点**，也没法把盘面和图标叠起来。
 * 所以贴图走 **CE 位图字体**（`craftengine/create/configuration/images/armmode.yml`，
 * 字体 `create:armmode`）：一张 PNG = 一个字符，用 MiniMessage / 组件插进文案。
 * PNG 由 `tools/bake_armmode_font.py` 从 `arcmenu/images/armmode/` 的同一批贴图烘出。
 *
 * 原面板 7 个视觉要素在这里的对应关系：
 * | 原 ArcMenu 节点 | Dialog 里的位置 |
 * | --- | --- |
 * | `title`（分配方法） | Dialog 标题文字 |
 * | `plate-current`（亮盘）+ `icon-current`（模式字形） | 标题左侧图标 + 正文里**当前模式**那个盘（[badgeChar] 的 current 分支） |
 * | `plate-next`（暗盘）+ `icon-next` | 正文里**其余模式**的盘（[badgeChar] 的非 current 分支） |
 * | `value`（模式名） | 正文「当前模式：xxx」一行（[currentLine]） |
 * | `glow`（下沿柔光） | 正文最后一行那条光带（[GLOW_CHAR]） |
 *
 * 盘面与图标在 ArcMenu 里是两个独立节点、可以叠在一起；字形没法叠，所以合成到同一张 PNG 里
 * （见 bake 脚本）。**图案本身没有重新设计**。
 *
 * ⚠ 位图字体只有 0xE400..0xE409 十个字形，**没有汉字**；组件的 `font` 会向下继承，
 * 所以「图标 + 中文」必须走 [iconWithText]（根不带字体），不能拿字形组件当根再 append 中文，
 * 否则中文会继承到位图字体里、客户端画成方框。详见 [iconWithText]。
 *
 * ## 交互
 *
 * 三个模式各一个按钮（点一下就生效并关闭），外加「关闭」。模式少（3 个），
 * 直接选比「左键切预览、右键确认」少一半点击，也不再需要「打开那一下右键被吃掉」那种 guard。
 *
 * @author linmumua
 */
object ArmModeDialogMath {

    /** CE 位图字体：`configuration/images/armmode.yml` 把 PNG 索引进这个字体（`create:armmode`）。 */
    const val FONT_NAMESPACE = "create"
    const val FONT_PATH = "armmode"

    // ---------------------------------------------------------------- 字形码位（必须与 armmode.yml 一致）

    /** 当前模式的盘（亮金盘）。顺序 = [ArmMode] 枚举顺序。 */
    private val BADGE_CURRENT = charArrayOf('\uE400', '\uE401', '\uE402')

    /** 其余模式的盘（暗盘）。顺序同上。 */
    private val BADGE_IDLE = charArrayOf('\uE403', '\uE404', '\uE405')

    /** 模式图标（标题 / 按钮左侧），原 `mode_*.png` 原图。顺序同上。 */
    private val ICON = charArrayOf('\uE406', '\uE407', '\uE408')

    /** 面板下沿柔光带，原 `glow.png`。 */
    const val GLOW_CHAR = "\uE409"

    /**
     * 盘字符。
     *
     * @param current true = 该模式是**当前**模式（亮盘），false = 其余模式（暗盘）
     */
    fun badgeChar(mode: ArmMode, current: Boolean): String =
        (if (current) BADGE_CURRENT else BADGE_IDLE)[mode.ordinal].toString()

    /** 模式图标字符（标题 / 按钮用）。 */
    fun iconChar(mode: ArmMode): String = ICON[mode.ordinal].toString()

    // ---------------------------------------------------------------- 组件组装（字体隔离）

    /** CE 位图字体（只有 [glyph] 用它）。 */
    val GLYPH_FONT: Key = Key.key(FONT_NAMESPACE, FONT_PATH)

    /**
     * 原版默认字体。
     *
     * 显式写 `minecraft:default` 而不是「不设字体」，是因为组件树的样式会**向下继承**：
     * 父组件的 `font` 会被没有自己字体的子组件沿用。详见 [iconWithText]。
     */
    val DEFAULT_FONT: Key = Key.key("minecraft", "default")

    /** 一个 CE 位图字形（自带字体，不继承外部样式）。 */
    fun glyph(char: String): Component = Component.text(char).font(GLYPH_FONT)

    /**
     * 「图标 + 文案」：**根不带字体**，位图字体只落在图标那一个子组件上。
     *
     * ## 为什么必须这样拼（这里是方框缺字的根因）
     *
     * 组件的 `font` 会向下继承：子组件自己没设字体时，沿用父组件（根）的字体。
     * 之前标题与模式按钮写成
     * ```
     * glyph(icon).append(Component.text(" ")).append(MM.deserialize("分配方法"))
     * ```
     * 根是**字形组件**，根字体 = `create:armmode`，于是后面的中文（以及那个分隔空格）
     * 全部继承到 `create:armmode` 里 —— 该位图字体只有 0xE400..0xE409 十个字形，没有汉字，
     * 客户端一律画成缺失字形（方框）。
     *
     * 同屏对照足以定位：同一份文案、同一个主题函数，
     * 「关闭」按钮（纯文本，根不带字体）显示正常，三个模式按钮（根是字形）全是方框。
     *
     * ## 现在的口径
     *
     * 根用 [Component.empty]（不带字体），图标自己带位图字体，文案显式钉回 [DEFAULT_FONT]。
     * 正文里三个盘那一行本来就是 `Component.empty` 根（纯字形，没有文字可被传染），不受影响。
     *
     * @param icon 位图字形字符（[iconChar] 的返回值）
     * @param text 已经反序列化好的文案组件
     */
    fun iconWithText(icon: String, text: Component): Component =
        Component.empty()
            .append(glyph(icon))
            .append(Component.text(" ").font(DEFAULT_FONT))
            .append(text.font(DEFAULT_FONT))

    /** 关闭按钮文案（纯文本，不带任何字形 —— 它本来就是同屏里显示正常的那一个）。 */
    fun closeText(): String = MuCreateTheme.muted(CLOSE_LABEL)

    // ---------------------------------------------------------------- 文案

    /** Dialog 标题（原面板的 `title` 节点）。 */
    const val TITLE_TEXT = "分配方法"

    /** Dialog 列表 / 日志里的外部标题（纯文本，不带字形）。 */
    const val WINDOW_TITLE = "机械臂 · 分配方法"

    /** 关闭按钮文案。 */
    const val CLOSE_LABEL = "关闭"

    /**
     * 三个盘在正文里的排列顺序：**当前模式排第一**（亮盘），其余按枚举顺序（暗盘）。
     *
     * 这样正文第一眼就是「现在是什么」，其余两个顺手对比；和原面板「左亮右暗」的语义一致。
     */
    fun badgeOrder(current: ArmMode): List<ArmMode> =
        listOf(current) + ArmMode.entries.filter { it != current }

    /** 正文「当前模式：轮询调度」。模式名用主题 value 色（与原面板 `COLOR_VALUE` 同一角色）。 */
    fun currentLine(current: ArmMode): String =
        MuCreateTheme.muted("当前模式：") + MuCreateTheme.value(current.label)

    /**
     * 模式按钮文案：当前模式标一个对勾，其余不标。
     *
     * 按钮文字本身不带图标 —— 图标是字形组件，由面板拼在文字前面（见 `ArmModeDialogPanel`）。
     */
    fun buttonLabel(mode: ArmMode, current: ArmMode): String =
        if (mode == current) MuCreateTheme.title(mode.label) + MuCreateTheme.success(" ✓")
        else MuCreateTheme.muted(mode.label)

    /**
     * 模式按钮的 tooltip：一句人话说明这个模式到底怎么选点。
     *
     * 文案取自 [ArmMode] 的枚举注释（原版 `ArmBlockEntity.searchForItem` 的扫描规则），
     * 玩家不用记「轮询 / 强制轮询」的字面差别。
     */
    fun description(mode: ArmMode): String = when (mode) {
        ArmMode.ROUND_ROBIN -> "从上一个点继续往后找，到末尾绕回开头；一个都收不了就从头重扫。"
        ArmMode.FORCED_ROUND_ROBIN -> "只看上一个点的下一个，它不收就一直等，绝不跳过。"
        ArmMode.PREFER_FIRST -> "永远从第一个点开始扫，谁先能收就用谁。"
    }

    /** 按钮 tooltip：模式说明；当前模式再加一句「已生效」。 */
    fun tooltip(mode: ArmMode, current: ArmMode): String =
        if (mode == current) {
            MuCreateTheme.muted(description(mode)) + MuCreateTheme.success("（当前已生效）")
        } else {
            MuCreateTheme.muted(description(mode))
        }

    /** 换成该模式后动作栏给一句确认（面板点完就关，反馈不能只留在日志里）。 */
    fun toast(mode: ArmMode): String =
        MuCreateTheme.muted("分配方法 → ") + MuCreateTheme.value(mode.label)

    // ---------------------------------------------------------------- Dialog 尺寸

    /** 按钮宽度（Paper 允许 1..1024）。 */
    const val BUTTON_WIDTH = 100

    /** 按钮列数：3 个模式 + 关闭 = 4 个按钮，2 列刚好两排。 */
    const val COLUMNS = 2

    /** 正文各行宽度（盘一行要放下 3 个 32px 的盘）。 */
    const val BODY_WIDTH = 240

    /**
     * 点板点出来的模式是否**需要写回**：和打开时一样就什么都不做（不写存档、不打日志）。
     *
     * 与 ArcMenu 路径的 `PanelSession.confirm()` 同口径：值没变就不写。
     */
    fun isChanged(opened: ArmMode, picked: ArmMode): Boolean = opened != picked

    // ---------------------------------------------------------------- 回调的距离护栏

    /**
     * Dialog 回调允许写回的最大距离（方块，按水平/垂直直线距离算）。
     *
     * Dialog 是**真正的窗口**，玩家点开之后可以走开再点按钮；ArcMenu 那条路径不需要这个护栏，
     * 因为它的 session 绑在世界内面板上、人走远就关闭了（`ArcMenuSessionClosedEvent`）。
     * 所以护栏只在 Dialog 回调里补，取值比原版交互距离（约 4.5）宽一点，避免贴边点击被误拒。
     */
    const val MAX_APPLY_DISTANCE: Double = 8.0

    /** 玩家是否还在允许写回的范围内（[distanceSquared] 是到机械臂方块中心的平方距离）。 */
    fun withinReach(distanceSquared: Double): Boolean =
        distanceSquared <= MAX_APPLY_DISTANCE * MAX_APPLY_DISTANCE
}
