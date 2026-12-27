package com.linmumua.mucreate

/**
 * 全插件统一的语义配色表。
 *
 * ## 为什么要有这个文件
 * ArcMenu 界面（机械臂「分配方法」面板、创造马达调值面板）、动作栏提示、HUD 文案此前各写各的十六进制，
 * 同一件事在不同界面里颜色不一致。这里把「颜色」收敛成**语义角色**：调用方只说这是标题、数值、输入点，
 * 不直接写色值，改动时只改这一处。
 *
 * ## 调色依据
 * 色值直接沿用 [com.linmumua.mucreate.hud.HudEncoding.PALETTE]（护目镜 HUD 已在用的品牌色），
 * 不另起一套语言：机械/工业调性，黄铜金作身份色、青绿作数值、淡蓝/淡黄区分输入与输出，
 * 红绿只留给失败与成功，避免同一行里多个高饱和色互相抢注意力。
 *
 * ## 用法
 * 拼 MiniMessage 时用 [input]、[output]、[take]、[deposit]、[value]、[title] 等辅助函数，不要手写 `<#RRGGBB>`：
 * ```
 * "${MuCreateTheme.muted("从 ")}${MuCreateTheme.take("置物台")}${MuCreateTheme.muted(" 中拿取物品")}"
 * ```
 *
 * @author linmumua
 */
object MuCreateTheme {

    // ---------------------------------------------------------------- 语义色

    /** 标题 / 身份色（黄铜金）。用于面板标题、区块小标题，全行最多一处。 */
    const val TITLE: Int = 0xE8B464

    /** 数值（青绿）。转速、应力、数量、坐标等「可变的量」用它。 */
    const val VALUE: Int = 0x8FE3D2

    /** 输入点（淡蓝）。机械臂的「从哪里拿」「输入面」，以及输入类动作提示。 */
    const val INPUT: Int = 0x4FC3F7

    /** 输出点（淡黄）。机械臂的「放到哪里」「输出面」，以及输出类动作提示。 */
    const val OUTPUT: Int = 0xE8B464

    /**
     * 取（TAKE）：与官方 Create 机械臂「从 %1$s 中拿取物品」的强调色一致。
     *
     * 机械臂的世界边框与播报文案统一使用 [TAKE] / [DEPOSIT]；
     * [INPUT] / [OUTPUT] 保留供其他既有输入输出主题使用。
     */
    const val TAKE: Int = 0x7FCDE0

    /**
     * 放（DEPOSIT）：与官方 Create 机械臂「将物品存储至 %1$s」的强调色一致。
     *
     * 官方色是米黄（比 [OUTPUT] 更浅），机械臂文案按官方走，见 [TAKE] 的说明。
     */
    const val DEPOSIT: Int = 0xDDD9A6

    /** 成功（绿）。仅在动作确实成功时使用，不做装饰。 */
    const val SUCCESS: Int = 0x55FF55

    /** 失败 / 过载 / 警告（红）。**只**保留给失败与危险，不要拿它做高亮。 */
    const val DANGER: Int = 0xFF5555

    /** 说明文字（浅灰）。最容易读的一档，长句正文默认用它。 */
    const val MUTED: Int = 0xAAAAAA

    /** 分隔符与低优先级粘合词（深灰），给 `»`、`/`、括号、括号内提示留呼吸空间。 */
    const val DIVIDER: Int = 0x555555

    // ---------------------------------------------------------------- 工具

    /** `0xRRGGBB` → `#RRGGBB`（MiniMessage 十六进制颜色标签用）。 */
    fun hex(rgb: Int): String = "#%06X".format(rgb and 0xFFFFFF)

    /** 用语义色包裹一段文本：`<#RRGGBB>text</#RRGGBB>`。 */
    fun color(rgb: Int, text: String): String {
        val h = hex(rgb)
        return "<$h>$text</$h>"
    }

    /** 标题：黄铜金 + 加粗。整行最多用一次。 */
    fun title(text: String): String = color(TITLE, "<bold>$text</bold>")

    /** 数值：青绿。 */
    fun value(text: String): String = color(VALUE, text)

    /** 输入点：淡蓝。 */
    fun input(text: String): String = color(INPUT, text)

    /** 输出点：淡黄。 */
    fun output(text: String): String = color(OUTPUT, text)

    /** 取：官方机械臂「拿取物品」的强调色（文案用，见 [TAKE]）。 */
    fun take(text: String): String = color(TAKE, text)

    /** 放：官方机械臂「存储至」的强调色（文案用，见 [DEPOSIT]）。 */
    fun deposit(text: String): String = color(DEPOSIT, text)

    /** 成功：绿。 */
    fun success(text: String): String = color(SUCCESS, text)

    /** 失败：红。 */
    fun danger(text: String): String = color(DANGER, text)

    /** 说明：浅灰。 */
    fun muted(text: String): String = color(MUTED, text)

    /** 分隔：深灰。 */
    fun divider(text: String): String = color(DIVIDER, text)

    /**
     * 机械臂输入/输出点标签：区分「从哪拿」与「放到哪」。
     *
     * @param input true 表示输入点（淡蓝），false 表示输出点（淡黄）
     */
    fun point(input: Boolean, text: String): String = if (input) input(text) else output(text)

    /**
     * 机械臂取放点的动作描述。
     *
     * 左（输入/TAKE）：`从 置物台 中拿取物品`
     * 右（输出/DEPOSIT）：`将物品存储至 置物台`
     *
     * 文案与配色都对齐官方 Create（`create.mechanical_arm.extract_from` /
     * `deposit_to`，颜色 [TAKE] / [DEPOSIT]），空格位置也沿用官方原文，
     * 这样玩家在插件里看到的措辞与原版机械臂完全一致。
     *
     * 可改的版本在 `messages/arm.yml`（`arm.extract_from` / `arm.deposit_to`）；
     * 本函数保留为**不依赖文案文件**的即时拼装（单测与主题演示用），
     * 需要热重载的播报请走 `MuText.line("arm.extract_from", …)`。
     *
     * @param input  true = 输入点，false = 输出点
     * @param target 目标名称（`置物台` / `传送带` / `木桶` …），会用对应色强调
     * @param preposition 输入点用的方位词，默认「中」；输出点固定「至」
     */
    fun pointAction(input: Boolean, target: String, preposition: String = "中"): String =
        if (input) {
            muted("从 ") + take(target) + muted(" ${preposition}拿取物品")
        } else {
            muted("将物品存储至 ") + deposit(target)
        }
}
