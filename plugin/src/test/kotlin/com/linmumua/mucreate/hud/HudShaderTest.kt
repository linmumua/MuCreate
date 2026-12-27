package com.linmumua.mucreate.hud

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * 着色器悬停 HUD 的纯逻辑口径。
 *
 * 这些断言钉住的是**服务端与 text.vsh 之间的契约**：编码位一旦错一位，字形会被画到屏幕别处或
 * 被当成普通文字露在 BossBar 位置上，而这种错误在服务端毫无报错，只能靠这里抓。
 *
 * @author linmumua
 */
class HudShaderTest {

    // ---------------------------------------------------------------- 颜色编码

    @Test
    fun `G 通道编码与着色器解码往返一致`() {
        for (kind in 0..3) for (row in 0 until HudEncoding.MAX_ROWS) for (arg in 0..7) {
            val g = HudEncoding.green(kind, row, arg)
            assertTrue(g in 0..255, "G 必须落在一个字节内：$g")
            assertEquals(Triple(kind, row, arg), HudEncoding.decode(g))
        }
    }

    @Test
    fun `越界的行号直接失败而不是静默错位`() {
        // row 只有 3 位：第 9 行若被截断会和第 1 行叠在一起，必须早失败
        assertFailsWith<IllegalArgumentException> { HudEncoding.green(0, 8, 0) }
        // kind 只有 2 位：0..3 合法，4 起越界
        assertFailsWith<IllegalArgumentException> { HudEncoding.green(4, 0, 0) }
    }

    @Test
    fun `标记颜色的 R 恒为魔数且半宽钳在一个字节`() {
        val c = HudEncoding.markerColor(HudEncoding.KIND_TEXT, 2, 4, 300)
        assertEquals(HudEncoding.MARKER, c.red())
        assertEquals(255, c.blue())
    }

    // ---------------------------------------------------------------- 位图图片字形

    @Test
    fun `图片 kind 的颜色 R 仍是魔数 且解码 kind 为 3`() {
        val c = HudEncoding.markerColor(HudEncoding.KIND_IMAGE, 3, 0, 120)
        assertEquals(HudEncoding.MARKER, c.red())
        val (kind, row, arg) = HudEncoding.decode(c.green())
        assertEquals(HudEncoding.KIND_IMAGE, kind)
        assertEquals(3, row)
        assertEquals(0, arg)
    }

    @Test
    fun `位图图标被识别为图片段且标题用 hoverpanel 字体并保留原色`() {
        val mm = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
        val g = TexturePanelLayout.ICON_GOGGLES
        val rows = HudEncoding.rowsOf(mm.deserialize("<font:create:hoverpanel>$g</font>动力学状态："))
        val segs = rows.single().segments
        // 首个段是图片段，文本就是护目镜码点
        assertTrue(segs.first().image, "护目镜应被识别为图片段：$segs")
        assertEquals(g.toString(), segs.first().text)
        // 宽度按图标实际前进量（护目镜 9），而不是一律按 CJK 9 之外的口径估
        assertEquals(TexturePanelLayout.iconAdvance(g), HudEncoding.width(g.toString()))

        val title = HudEncoding.titles(rows).single()
        val glyph = findTextGlyph(title.component, g)
        assertNotNull(glyph, "标题里应保留护目镜字形")
        // 图片字形必须挂 create:hoverpanel 字体（默认字体没有这些 PUA 码位）
        assertEquals(net.kyori.adventure.key.Key.key("create", "hoverpanel"), glyph.style().font())
        // 顶点色 R 仍是魔数；G 高位 kind == 3（着色器据此走"白色不着色"分支）
        val v = requireNotNull(glyph.color()).value()
        assertEquals(HudEncoding.MARKER, (v shr 16) and 0xFF)
        assertEquals(HudEncoding.KIND_IMAGE, ((v shr 8) and 0xFF) shr 6)
    }

    @Test
    fun `转速与应力图标按各自前进量计入宽度`() {
        assertEquals(TexturePanelLayout.iconAdvance(TexturePanelLayout.ICON_RPM), HudEncoding.width("${TexturePanelLayout.ICON_RPM}"))
        assertEquals(TexturePanelLayout.iconAdvance(TexturePanelLayout.ICON_STRESS), HudEncoding.width("${TexturePanelLayout.ICON_STRESS}"))
    }

    @Test
    fun `着色器把 kind 3 当图片保留贴图颜色 并放行 kind 3 拒绝 kind 4`() {
        val vsh = shaderText()
        // kind 3 与文字 kind 0 同一套位移，但颜色改成白色（乘贴图 = 保留原色）
        assertTrue(vsh.contains("if (kind == 0 || kind == 3)"), "kind 3 应与文字分支共用位移")
        assertTrue(vsh.contains("vec4(1.0, 1.0, 1.0, Color.a)"), "图片分支必须白色不着色")
        assertTrue(vsh.contains("if (kind > 3) return false;"), "护栏必须放行 kind 3、拒绝 kind 4")
    }

    private fun findTextGlyph(component: net.kyori.adventure.text.Component, glyph: Char): net.kyori.adventure.text.TextComponent? {
        if (component is net.kyori.adventure.text.TextComponent && component.content().contains(glyph)) return component
        for (child in component.children()) findTextGlyph(child, glyph)?.let { return it }
        return null
    }

    @Test
    fun `护目镜文案用到的颜色都映射回自身的调色板档`() {
        // 文案颜色必须正好是调色板里的一档，否则映射到"最近色"后观感会偏
        val used = mapOf(0xE8B464 to 3, 0x8FE3D2 to 4, 0x4FC3F7 to 5, 0xFF5555 to 6, 0x55FF55 to 7, 0xAAAAAA to 1, 0x555555 to 2)
        for ((rgb, idx) in used) {
            assertEquals(idx, HudEncoding.paletteIndex(net.kyori.adventure.text.format.TextColor.color(rgb)))
        }
        assertEquals(0, HudEncoding.paletteIndex(null))
    }

    @Test
    fun `着色器调色板与服务端调色板逐项一致`() {
        val vsh = shaderText()
        val body = vsh.substringAfter("MC_HUD_PALETTE[8] = vec3[8](").substringBefore(");")
        val values = Regex("""vec3\(([0-9.]+),\s*([0-9.]+),\s*([0-9.]+)\)""").findAll(body).toList()
        assertEquals(HudEncoding.PALETTE.size, values.size)
        for ((i, m) in values.withIndex()) {
            val p = HudEncoding.PALETTE[i]
            val expect = listOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
            val got = m.groupValues.drop(1).map { Math.round(it.toDouble() * 255).toInt() }
            assertEquals(expect, got, "第 $i 档颜色不一致")
        }
        assertTrue(vsh.contains("MC_HUD_MARKER = ${HudEncoding.MARKER};"))
    }

    // ---------------------------------------------------------------- 排版

    @Test
    fun `宽度估算 ASCII 查表 CJK 按 9`() {
        assertEquals(6 + 2 + 6, HudEncoding.width("A:B"))
        assertEquals(18, HudEncoding.width("转速"))
        // 粗体每字形 +1
        assertEquals(20, HudEncoding.width("转速", bold = true))
    }

    @Test
    fun `第 0 行半宽扣掉边框字形的前进量并保持非负`() {
        val frame = HudEncoding.FRAME_ADVANCE
        // 足够宽：B = (文字 + 边框)/2 - 边框，着色器 lineLeft = gw/2 - B 正好落在文字起点
        val (b, pad) = HudEncoding.firstRowHalf(200)
        assertEquals(0, pad)
        assertEquals((200 + frame) / 2 - frame, b)
        // 太窄：补空格把总宽撑到 B ≥ 0（B 通道无符号）
        val (b2, pad2) = HudEncoding.firstRowHalf(0)
        assertTrue(b2 >= 0)
        assertTrue(pad2 > 0)
    }

    @Test
    fun `MiniMessage 拆行保留颜色并在 8 行处截断`() {
        val mm = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
        val rows = HudEncoding.rowsOf(mm.deserialize("<color:#E8B464>标题</color>\n<gray>转速：</gray><color:#8FE3D2>64 RPM</color>"))
        assertEquals(2, rows.size)
        assertEquals(3, rows[0].segments.single().palette)
        assertEquals(listOf(1, 4), rows[1].segments.map { it.palette })

        val many = HudEncoding.rowsOf(mm.deserialize((1..12).joinToString("\n") { "L$it" }))
        assertEquals(HudEncoding.MAX_ROWS, many.size)
    }

    @Test
    fun `每行一条标题 背景与边框只出现在第 0 行`() {
        val mm = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
        val rows = HudEncoding.rowsOf(mm.deserialize("a\nbb\nccc"))
        val titles = HudEncoding.titles(rows)
        assertEquals(rows.size, titles.size)
        val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
        assertEquals(HudEncoding.FRAME_GLYPHS, plain.serialize(titles[0].component).count { it.toString() == HudEncoding.BLOCK_CHAR })
        assertTrue(titles.drop(1).none { plain.serialize(it.component).contains(HudEncoding.BLOCK_CHAR) })
        // 非首行半宽与原版 BossBar 居中同口径（整数除法）
        assertEquals(rows[2].width / 2, titles[2].textHalf)
    }

    // ---------------------------------------------------------------- lore

    @Test
    fun `过载时网络行显示需求 容量与过载`() {
        val content = com.linmumua.mucreate.hover.LoreContent(title = "动力学状态", lines = listOf("<gray>转速</gray>"))
        val text = HudLore.compose(content, HudLore.Stress(demandSU = 300.0, capacitySU = 256.0))
        assertTrue(text.contains("300 / 256 SU"))
        assertTrue(text.contains("过载"))
        val ok = HudLore.compose(content, HudLore.Stress(demandSU = 64.0, capacitySU = 256.0))
        assertTrue(ok.contains("正常"))
        // 无网络数据不凭空造一行
        assertEquals(text.lines().size - 1, HudLore.compose(content, null).lines().size)
    }

    @Test
    fun `只保留标题行护目镜图标 其余数据行不再注入任何图标`() {
        val content = com.linmumua.mucreate.hover.LoreContent(
            title = "动力学状态",
            lines = listOf("<gray>转速：</gray><color:#8FE3D2>{rpm} RPM</color>".replace("{rpm}", "64")),
        )
        // 过载状态：护目镜保留，转速 / 应力 / 过载图标都不应出现
        val text = HudLore.compose(content, HudLore.Stress(demandSU = 300.0, capacitySU = 256.0))
        assertTrue(text.contains(TexturePanelLayout.ICON_GOGGLES.toString()), "标题行缺护目镜图标")
        // 唯一的图标都走 hoverpanel 字体（否则 PUA 码位变豆腐块）
        assertTrue(text.contains("<font:create:hoverpanel>"), "护目镜图标必须套 hoverpanel 字体")
        for (icon in listOf(
            TexturePanelLayout.ICON_RPM,
            TexturePanelLayout.ICON_STRESS,
            TexturePanelLayout.ICON_OK,
            TexturePanelLayout.ICON_OVERLOAD,
        )) {
            assertTrue(!text.contains(icon.toString()), "不应再出现图标码点 0x${icon.code.toString(16)}")
        }
        // 文案内容不变，原来标题里的齿轮兜底也不再出现
        assertTrue(!text.contains("\u2699"), "标题行不应再带齿轮")
        assertTrue(text.contains("64 RPM") && text.contains("300 / 256 SU") && text.contains("过载"))

        // 正常状态同样不带正常 / 过载图标
        val ok = HudLore.compose(content, HudLore.Stress(demandSU = 64.0, capacitySU = 256.0))
        assertTrue(!ok.contains(TexturePanelLayout.ICON_OK.toString()), "正常状态不应带正常图标")
        assertTrue(!ok.contains(TexturePanelLayout.ICON_OVERLOAD.toString()), "正常状态不应带过载图标")
        assertTrue(!ok.contains(TexturePanelLayout.ICON_STRESS.toString()), "网络行不应带应力图标")
    }

    @Test
    fun `数据行宽度与不含图标时一致`() {
        val mm = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage()
        val line = "<gray>转速：</gray><color:#8FE3D2>64 RPM</color>"
        val content = com.linmumua.mucreate.hover.LoreContent(title = "动力学状态", lines = listOf(line))
        val text = HudLore.compose(content, HudLore.Stress(demandSU = 64.0, capacitySU = 256.0))
        val rows = HudEncoding.rowsOf(mm.deserialize(text))
        // 数据行（第 1 行）宽度 = 该行文案单独解析的宽度：没有图标带来的额外增量
        val standalone = HudEncoding.rowsOf(mm.deserialize(line)).single().width
        assertEquals(standalone, rows[1].width, "转速行不应因图标变宽")
        // 网络行（第 2 行）同理，不含应力 / 状态图标增量
        val network = HudLore.NETWORK_LINE
            .replace("{demand}", com.linmumua.mucreate.hover.HoverText.format(64.0))
            .replace("{capacity}", com.linmumua.mucreate.hover.HoverText.format(256.0))
            .replace("{status}", HudLore.STATUS_OK)
        val networkWidth = HudEncoding.rowsOf(mm.deserialize(network)).single().width
        assertEquals(networkWidth, rows[2].width, "网络行不应因图标变宽")
    }

    // ---------------------------------------------------------------- 配置

    @Test
    fun `hover 段缺省为 shader 与默认位置缩放颜色`() {
        val warn = ArrayList<String>()
        assertEquals(HudSettings.DEFAULT, HudSettings.parse(null, warn))
        // 默认模式为 shader（着色器面板）；位置默认上移一点、大小为 0.8 的 1.8 倍
        assertEquals(HudSettings.Mode.SHADER, HudSettings.DEFAULT.mode)
        assertEquals(40, HudSettings.DEFAULT.offsetX)
        assertEquals(8, HudSettings.DEFAULT.offsetY)
        assertEquals(1.0, HudSettings.DEFAULT.scale)
        assertTrue(warn.isEmpty())
    }

    @Test
    fun `hover 段解析模式 位置与颜色 非法值回落并告警`() {
        val warn = ArrayList<String>()
        val s = HudSettings.parse(
            mapOf(
                "mode" to "Entity",
                "shader" to mapOf(
                    "position" to mapOf("x" to 20, "y" to "-4"),
                    "background-color" to "#112233",
                    "border-color" to "not-a-color",
                ),
            ),
            warn,
        )
        assertEquals(HudSettings.Mode.ENTITY, s.mode)
        assertEquals(20, s.offsetX)
        assertEquals(-4, s.offsetY)
        assertEquals(0xFF112233.toInt(), s.backgroundArgb)
        assertEquals(HudSettings.DEFAULT_BORDER, s.borderArgb)
        assertEquals(1, warn.size)

        val warn2 = ArrayList<String>()
        val bad = HudSettings.parse(mapOf("mode" to "gl", "shader" to mapOf("position" to mapOf("x" to 5000))), warn2)
        assertEquals(HudSettings.Mode.SHADER, bad.mode)
        assertEquals(HudSettings.DEFAULT.offsetX, bad.offsetX)
        assertEquals(2, warn2.size)
    }

    @Test
    fun `hover 段解析缩放 越界或非法回落默认并告警`() {
        val ok = HudSettings.parse(mapOf("shader" to mapOf("scale" to 1.5)), ArrayList())
        assertEquals(1.5, ok.scale)
        assertEquals(0.5, HudSettings.parse(mapOf("shader" to mapOf("scale" to "0.5")), ArrayList()).scale)

        // 低于下限 / 高于上限 / 非数字 一律回落默认并各记一条告警
        for (raw in listOf<Any>("0.1", 5, "abc", -1)) {
            val warn = ArrayList<String>()
            val s = HudSettings.parse(mapOf("shader" to mapOf("scale" to raw)), warn)
            assertEquals(HudSettings.DEFAULT_SCALE, s.scale, "缩放 '$raw' 应回落到默认值")
            assertEquals(1, warn.size, "缩放 '$raw' 应产生一条告警")
        }
    }

    @Test
    fun `颜色解析支持 RRGGBB 与 AARRGGBB`() {
        assertEquals(0xFFFF0000.toInt(), HudSettings.parseColor("#FF0000"))
        assertEquals(0x80FF0000.toInt(), HudSettings.parseColor("80FF0000"))
        assertNull(HudSettings.parseColor("#FFF"))
        assertNull(HudSettings.parseColor("#GG0000"))
    }

    // ---------------------------------------------------------------- 着色器常量写入

    @Test
    fun `ARGB 换算成 GLSL vec4 各分量 0 到 1`() {
        assertEquals("vec4(1.0000, 0.0000, 0.5020, 0.2510)", HudShaderWriter.vec4Of(0x40FF0080))
    }

    @Test
    fun `重写常量块只改标记之间的内容`() {
        val src = "head\n${HudShaderWriter.BEGIN}\nold\n${HudShaderWriter.END}\ntail"
        val s = HudSettings(offsetX = -30, offsetY = 15)
        val out = assertNotNull(HudShaderWriter.rewrite(src, s))
        assertTrue(out.startsWith("head\n"))
        assertTrue(out.endsWith("\ntail"))
        assertTrue(out.contains("vec2(-30.0, 15.0)"))
        assertTrue(!out.contains("old"))
        // 没有标记（文件被换成别的着色器）→ 不写
        assertNull(HudShaderWriter.rewrite("void main(){}", s))
    }

    @Test
    fun `常量块写入缩放值且默认无多余尾零`() {
        assertTrue(HudShaderWriter.constBlock(HudSettings(scale = 1.25)).contains("const float MC_HUD_SCALE = 1.25;"))
        assertTrue(HudShaderWriter.constBlock(HudSettings(scale = 1.0)).contains("const float MC_HUD_SCALE = 1.0;"))
        assertTrue(HudShaderWriter.constBlock(HudSettings(scale = 2.0)).contains("const float MC_HUD_SCALE = 2.0;"))
        // 出厂默认 0.8，写出来正好是 0.8（否则首次启动会无谓改写一次 text.vsh）
        assertTrue(HudShaderWriter.constBlock(HudSettings.DEFAULT).contains("const float MC_HUD_SCALE = 1.0;"))
    }

    @Test
    fun `资源包里出厂的常量块等于默认配置生成的常量块`() {
        // 否则首次启动会无谓地改写一次 text.vsh 并要求 /ce reload
        val vsh = shaderText()
        val block = vsh.substring(vsh.indexOf(HudShaderWriter.BEGIN), vsh.indexOf(HudShaderWriter.END) + HudShaderWriter.END.length)
        assertEquals(HudShaderWriter.constBlock(HudSettings.DEFAULT), block.replace("\r\n", "\n"))
    }

    @Test
    fun `着色器满足 ArcMenu host 合并契约`() {
        val vsh = shaderText()
        // #version 必须只在首行、全文仅一处（ArcMenu 以本文件为 host 追加自己的 main）
        assertEquals(1, Regex("(?m)^#version").findAll(vsh).count(), "#version 必须只在首行出现一次")
        assertTrue(vsh.lineSequence().first().startsWith("#version"), "首行必须是 #version")
        // 只有一个 void main()，且其第一句是 HUD 快速路径（改名后成为 ArcMenu 的 host body）
        assertEquals(1, Regex("""void\s+main\s*\(\s*\)""").findAll(vsh).count(), "全文只能有一个 void main()")
        val firstStmt = vsh.substringAfter("void main()").trimStart().removePrefix("{").trimStart()
        assertTrue(firstStmt.startsWith("if (mucreate_hud_main()) return;"), "main 第一句必须是 if (mucreate_hud_main()) return;")
        // 不自带 globals 的 include（由 ArcMenu 追加；重复声明会编译失败）
        assertTrue(!vsh.contains("#include <minecraft:globals.glsl>"), "不得自带 globals include")
        // 标准顶点接口要自己声明（ArcMenu 追加的代码依赖这些名字在作用域内）
        assertTrue(vsh.contains("layout(location = 0) in vec3 Position;"), "必须自行声明 Position")
        assertTrue(vsh.contains("#include <minecraft:projection.glsl>"), "必须 include projection")
        assertTrue(vsh.contains("#include <minecraft:dynamictransforms.glsl>"), "必须 include dynamictransforms")
    }

    @Test
    fun `着色器对 R=254 误伤设有护栏且行数与服务端口径一致`() {
        val vsh = shaderText()
        assertTrue(vsh.contains("if (kind > 3) return false;"), "必须有 kind>3 护栏")
        assertTrue(vsh.contains("if (row >= MC_HUD_MAX_ROWS) return false;"), "必须有行号上界护栏")
        assertTrue(vsh.contains("MC_HUD_MAX_HALF"), "必须有半宽上界常量")
        // 着色器的行数上界必须与服务端 HudEncoding.MAX_ROWS 一致（口径钉住）
        val declared = Regex("""MC_HUD_MAX_ROWS\s*=\s*(\d+)""").find(vsh)?.groupValues?.get(1)?.toInt()
        assertEquals(HudEncoding.MAX_ROWS, declared, "着色器 MC_HUD_MAX_ROWS 必须等于 HudEncoding.MAX_ROWS")
    }

    private fun shaderText(): String {
        val f = File("../craftengine/create/resourcepack/assets/minecraft/shaders/core/text.vsh")
        assertTrue(f.isFile, "找不到 ${f.absolutePath}")
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }
}
