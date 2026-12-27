package com.linmumua.mucreate.hud

import com.linmumua.mucreate.hover.HoverText
import com.linmumua.mucreate.hover.LoreContent

/**
 * 着色器面板的 lore 组装（纯函数）：在护目镜原有内容（标题 + 转速 + 应力行）之后，
 * 追加所在网络的应力需求 / 容量与过载状态。
 *
 * 文案只用 [HudEncoding.PALETTE] 里有的颜色，避免映射到最近色后观感跑偏。
 *
 * @author linmumua
 */
object HudLore {

    /**
     * 网络应力与状态合成一行（MiniMessage）。整块面板由 [HudEncoding] 拆成若干条 BossBar 标题：
     * **每个文字行 = 一条 BossBar**；背景与四条边框（共 [HudEncoding.FRAME_GLYPHS] 个 █ 字形）
     * 画在**第 0 行开头**，不单独占一条 BossBar。总行数上限由 [HudEncoding.MAX_ROWS]（= 8，
     * 因为 row 字段只有 3 位）决定，超出的行会被截断；宽度上限由 [HudEncoding.fits] 判定。
     * 这里只负责拼这一段文案，行数 / 宽度约束都在编码层处理。
     */
    const val NETWORK_LINE =
        "<gray>网络应力：</gray><color:#4FC3F7>{demand} / {capacity} SU</color> {status}"
    const val STATUS_OVERLOADED = "<color:#FF5555><b>过载</b></color>"
    const val STATUS_OK = "<color:#55FF55>正常</color>"

    /** 网络应力快照（与 GearNetwork.NetworkStress 同义，解耦以便单测）。 */
    data class Stress(val demandSU: Double, val capacitySU: Double) {
        val overloaded: Boolean get() = demandSU > capacitySU
    }

    /** 整个面板的 MiniMessage（`\n` 分行）；[stress] 为 null 时不追加网络行。 */
    fun compose(content: LoreContent, stress: Stress?): String {
        val sb = StringBuilder()
        // 标题行：前缀改成护目镜位图字形（着色器模式由 HudEncoding 识别为图片 kind 3），正文不再带齿轮。
        val caption = content.caption
            ?.takeIf { it.isNotBlank() }
            ?.let { HoverText.get("header.caption", "name" to it) }
            ?: ""
        val headerText = HoverText.get(
            "header.line",
            "icon" to "",
            "title" to content.title,
            "caption" to caption,
        )
        sb.append(icon(TexturePanelLayout.ICON_GOGGLES)).append(headerText)
        // 数据行只保留正文：转速 / 应力 / 正常 / 过载等图标一律不再注入（仅标题行保留护目镜图标）。
        for (line in content.lines) {
            sb.append('\n')
            sb.append(line)
        }
        if (stress != null && !content.placeholder) {
            sb.append('\n')
            // 网络行同样只保留正文，不再加应力前缀与正常 / 过载后缀图标。
            sb.append(
                NETWORK_LINE
                    .replace("{demand}", HoverText.format(stress.demandSU))
                    .replace("{capacity}", HoverText.format(stress.capacitySU))
                    .replace("{status}", if (stress.overloaded) STATUS_OVERLOADED else STATUS_OK),
            )
        }
        return sb.toString()
    }

    /**
     * 把位图图标码点包进 `create:hoverpanel` 字体：默认字体没有这些 PUA 码位，不包会变豆腐块。
     * 返回的字形串交由 [HudEncoding.rowsOf] 识别为图片段（kind 3）。
     *
     * 目前只剩标题行的护目镜图标会用到它；转速 / 应力 / 正常 / 过载图标常量仍保留在
     * [TexturePanelLayout] 里以便日后复用，但不再注入文本。
     */
    private fun icon(c: Char): String = "<font:${TexturePanelLayout.fontKey()}>$c</font>"
}
