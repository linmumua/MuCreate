package com.linmumua.mucreate.hover

import com.linmumua.mucreate.message.MuText
import kotlin.math.abs

/**
 * 悬停面板的玩家可见文案（Create「工程师护目镜」风格）。
 *
 * ## 加载已经统一到 [MuText]
 *
 * 本类此前自带一份 SnakeYAML 加载器 + `by lazy` 一次性缓存，改文案必须重启服务器。
 * 现在取值全部委托给 [MuText]（章节 `hover`）：
 * 1. `plugins/MuCreate/messages/hover.yml`（服主可改，只写想改的键）；
 * 2. jar 内 `messages/hover.yml`；
 * 3. [DEFAULTS]（资源缺失 / 单测环境下的兜底）。
 *
 * `/mucreate reload` 之后立刻生效 —— 本类不再持有任何缓存。
 * [compose] 仍是纯函数（只是逐行取模板再拼），渲染侧照旧 `MiniMessage.deserialize` 一次。
 *
 * ## 为什么是 MiniMessage
 * 旧实现用 `§` 颜色码拼纯文本，无法做「值青蓝色 + 单位 + 灰色说明」这种同段双色排版。
 * 现在每条行模板都是完整的一行 MiniMessage（颜色、单位、说明都写在模板里），
 * [compose] 只负责把标题行和正文行拼起来。
 *
 * @author linmumua
 */
object HoverText {

    /** 兜底文案：与 `messages/hover.yml` 逐字一致，避免两份口径分叉。 */
    private val DEFAULTS: Map<String, String> = mapOf(
        "header.icon" to "⚙",
        "header.title" to "动力学状态",
        "header.line" to "<color:#E8B464><b>{icon} {title}：</b></color>{caption}",
        "header.caption" to " <dark_gray>{name}</dark_gray>",
        "line.rpm" to "<gray>转速：</gray><color:#8FE3D2>{rpm} RPM</color>{dir} <dark_gray>当前转速</dark_gray>",
        "line.stress" to "<gray>应力影响：</gray><color:#4FC3F7>{stress} SU</color> <dark_gray>当前速度应力值</dark_gray>",
        "line.capacity" to "<gray>应力容量：</gray><color:#4FC3F7>{stress} SU</color> <dark_gray>当前速度应力容量</dark_gray>",
        "line.consume" to "<gray>应力影响：</gray><color:#4FC3F7>{stress} SU</color> <dark_gray>当前速度应力值</dark_gray>",
        "line.unavailable" to "<gray>应力：</gray><dark_gray>未接入</dark_gray>",
        "dir.forward" to " <gray>（正转）</gray>",
        "dir.reversed" to " <gray>（反转）</gray>",
        "placeholder.heading" to "没有目标",
        "placeholder.title" to "<color:#F5A623>{heading}</color>",
        "placeholder.line1" to "<gray>看起来这个{name}没有被分配任何目标。</gray>",
        "placeholder.line2" to "<gray>手持{name}，右键选取传送带、置物台、漏斗或其他元件来设置目标。</gray>",
        "goggles.item" to "create:goggles",
    )

    /** 取一条文案并替换 `{name}` 形式的占位符。 */
    fun get(key: String, vararg placeholders: Pair<String, String>): String =
        MuText.lineOr("hover.$key", DEFAULTS[key] ?: key, *placeholders)

    /** 护目镜门槛用的物品 id（`create:goggles` 或 `minecraft:golden_helmet` 之类）。 */
    fun gogglesItemId(): String = get("goggles.item")

    /**
     * 生成转速行。
     *
     * @param signedRpm 带符号转速（RPM）。`null` 或绝对值 < 0.05 视为停转，显示 `0 RPM` 且不带方向；
     *   符号仅用于区分正转 / 反转（口径见 `BlockLoreProvider` 的转速来源注释）。
     */
    fun rpmLine(signedRpm: Double?): String {
        val rpm = signedRpm ?: 0.0
        val stopped = abs(rpm) < 0.05
        val dir = when {
            stopped -> ""
            rpm > 0.0 -> get("dir.forward")
            else -> get("dir.reversed")
        }
        // 数值一律取绝对值，方向由 {dir} 后缀表达，与「正负号」二选一的口径一致
        return get("line.rpm", "rpm" to format(abs(rpm)), "dir" to dir)
    }

    /**
     * 生成应力行（仪表用：所在网络的需求应力）。
     *
     * @param stressSU 需求应力（su）；`null` 表示工程尚未接入应力数据，显示「未接入」而不是编造数值。
     */
    fun stressLine(stressSU: Double?): String =
        if (stressSU == null) get("line.unavailable") else get("line.stress", "stress" to format(stressSU))

    /** 消耗件的应力行：[demandSU] = 应力系数 × |RPM|。 */
    fun consumeLine(demandSU: Double): String = get("line.consume", "stress" to format(demandSU))

    /** 动力源的应力行：[capacitySU] 为该源的应力容量。 */
    fun capacityLine(capacitySU: Double): String = get("line.capacity", "stress" to format(capacitySU))

    /**
     * 需要目标但没有目标时的替代块正文（橙色标题行 + 多行灰色说明）。
     *
     * @param name 该部件中文名（如「机械手」），据此生成说明，不硬套某一件。
     * @return 依次为：橙色标题行、两行灰色说明。
     */
    fun placeholderLines(name: String): List<String> = listOf(
        get("placeholder.title", "heading" to get("placeholder.heading")),
        get("placeholder.line1", "name" to name),
        get("placeholder.line2", "name" to name),
    )

    /**
     * 把 [LoreContent] 组装成一段完整的 MiniMessage 字符串（标题行 + 换行 + 正文各行）。
     *
     * 渲染侧只需 `MiniMessage.miniMessage().deserialize(compose(content))` 一次，
     * 因此这里做成纯函数，便于单测钉住「标题 / 字段 / 占位块」的排版结构。
     */
    fun compose(content: LoreContent): String {
        val caption = content.caption
            ?.takeIf { it.isNotBlank() }
            ?.let { get("header.caption", "name" to it) }
            ?: ""
        val sb = StringBuilder()
        sb.append(
            get(
                "header.line",
                "icon" to get("header.icon"),
                "title" to content.title,
                "caption" to caption,
            ),
        )
        for (line in content.lines) {
            sb.append('\n')
            sb.append(line)
        }
        return sb.toString()
    }

    /** 数值显示：整数不带小数点，其它保留一位（与 `DrivetrainText.format` 同口径）。 */
    fun format(value: Double): String = if (abs(value - value.toInt()) < 0.05) {
        value.toInt().toString()
    } else {
        String.format(java.util.Locale.ROOT, "%.1f", value)
    }
}
