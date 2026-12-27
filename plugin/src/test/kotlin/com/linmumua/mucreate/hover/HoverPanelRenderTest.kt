package com.linmumua.mucreate.hover

import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 渲染侧契约：`HoverText.compose` 产出的 MiniMessage 必须能被 `MiniMessage.deserialize` 成功解析，
 * 且纯文本里能看到标题 / 数值 / 单位 / 占位说明。
 *
 * 这条测试的价值：模板写错标签（比如少个 `</color>` 或用了不存在的 tag）在游戏里只会静默不刷新面板，
 * 很难定位；这里在单测阶段就能抓到。
 *
 * @author linmumua
 */
class HoverPanelRenderTest {

    private fun plain(mini: String): String =
        PlainTextComponentSerializer.plainText().serialize(MiniMessage.miniMessage().deserialize(mini))

    @Test
    fun `正常数据面板可解析且含标题与数值`() {
        val content = LoreContent(
            title = HoverText.get("header.title"),
            lines = listOf(HoverText.rpmLine(128.0), HoverText.capacityLine(256.0)),
            caption = "水车",
        )
        val text = plain(HoverText.compose(content))
        assertTrue(text.contains("动力学状态"), text)
        assertTrue(text.contains("128 RPM"), text)
        assertTrue(text.contains("256 SU"), text)
        assertTrue(text.contains("水车"), text)
    }

    @Test
    fun `占位块面板可解析且含没有目标`() {
        val content = LoreContent(
            title = HoverText.get("header.title"),
            lines = HoverText.placeholderLines("机械手"),
            caption = "机械手",
            placeholder = true,
        )
        val text = plain(HoverText.compose(content))
        assertTrue(text.contains("没有目标"), text)
        assertTrue(text.contains("机械手"), text)
        assertTrue(text.contains("右键选取"), text)
    }
}
