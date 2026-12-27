package com.linmumua.mucreate.hud

import org.yaml.snakeyaml.Yaml
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 贴图悬停面板（hover.mode: texture）的纯逻辑与资源契约。
 *
 * 覆盖三块：
 * 1. 布局纯函数（宽度→段数、负空格总和、行分档、补白闭合）；
 * 2. `hover.texture.*` 配置解析（含非法值回落）；
 * 3. 资源包 `hoverpanel.json` 与 PNG 的一致性（文件存在、advance 与常量吻合、码位不冲突）。
 *
 * 测试工作目录是 `plugin/`，资源用相对路径 `../craftengine/...` 访问（与 HudShaderTest 同口径）。
 *
 * @author linmumua
 */
class TexturePanelTest {

    // ---------------------------------------------------------------- 布局：宽度→段数

    @Test
    fun `内容越宽中段数越多且面板宽是整段`() {
        for (content in listOf(0, 10, 40, 80, 200, 1000)) {
            val n = TexturePanelLayout.middleCount(content)
            val w = TexturePanelLayout.panelWidth(n)
            assertTrue(n >= 0, "中段数不能为负：$n")
            // 面板宽必须能整块拼出（左右端 + n 个中段）
            assertEquals(2 * TexturePanelLayout.CAP_ADV + n * TexturePanelLayout.MID_ADV, w)
            // 面板宽必须容得下内容 + 两侧留白（否则文字会被截）
            assertTrue(w >= content + 2 * TexturePanelLayout.INNER_PAD, "宽度 $w 容不下内容 $content")
        }
        // 更宽的内容 → 段数单调不减
        assertTrue(TexturePanelLayout.middleCount(200) >= TexturePanelLayout.middleCount(40))
    }

    // ---------------------------------------------------------------- 布局：负空格

    @Test
    fun `任意像素偏移都能精确拆成阶梯字形`() {
        for (px in -300..300) {
            val chars = TexturePanelLayout.offsetChars(px)
            assertEquals(px, TexturePanelLayout.offsetTotal(chars), "偏移 $px 未精确编码：'$chars'")
        }
        assertEquals("", TexturePanelLayout.offsetChars(0))
    }

    @Test
    fun `回到行首的负空格总和恰好等于面板宽`() {
        val rows = listOf(
            TexturePanelLayout.RowInput("aaaa", 20),
            TexturePanelLayout.RowInput("bb", 10),
        )
        for (plan in TexturePanelLayout.planRows(rows)) {
            // returnOffset 是 -panelWidth，其绝对值（负空格总和）就是面板宽
            assertEquals(plan.panelWidth, TexturePanelLayout.negativeSpaceTotal(plan))
            assertEquals(-plan.panelWidth, plan.returnOffset)
            // 左补白 + 内容 + 右补白 = 面板宽（保证每条 BossBar 净前进量一致）
            assertEquals(plan.panelWidth, plan.leadingPad + plan.contentWidth + plan.trailingPad)
            assertTrue(plan.leadingPad >= 0 && plan.trailingPad >= 0)
        }
    }

    // ---------------------------------------------------------------- 布局：行分档

    @Test
    fun `行分档 首行圆顶 末行圆底 中间平接 单行四角皆圆`() {
        assertEquals(TexturePanelLayout.StripTier.ONLY, TexturePanelLayout.tier(0, 1))
        assertEquals(TexturePanelLayout.StripTier.TOP, TexturePanelLayout.tier(0, 3))
        assertEquals(TexturePanelLayout.StripTier.MIDDLE, TexturePanelLayout.tier(1, 3))
        assertEquals(TexturePanelLayout.StripTier.BOTTOM, TexturePanelLayout.tier(2, 3))
        // 两行：上圆顶 + 下圆底
        assertEquals(TexturePanelLayout.StripTier.TOP, TexturePanelLayout.tier(0, 2))
        assertEquals(TexturePanelLayout.StripTier.BOTTOM, TexturePanelLayout.tier(1, 2))
    }

    // ---------------------------------------------------------------- 组装字符串结构

    @Test
    fun `每条 BossBar 背景含整段中段数并带上正文`() {
        val rows = listOf(
            TexturePanelLayout.RowInput("<gray>标题</gray>", 30),
            TexturePanelLayout.RowInput("<gray>转速</gray>", 12),
            TexturePanelLayout.RowInput("<gray>应力</gray>", 18),
        )
        val plans = TexturePanelLayout.planRows(rows)
        val n = plans.first().middleTiles
        val out = TexturePanelLayout.composeRows(rows, offsetX = 0)
        assertEquals(rows.size, out.size, "每个文字行一条 BossBar")
        for ((i, s) in out.withIndex()) {
            assertTrue(s.startsWith("<!shadow>"), "必须禁用阴影：" + s.take(12))
            val (l, m, r) = TexturePanelLayout.STRIP_CODEPOINTS.getValue(plans[i].tier)
            assertEquals(n, s.count { it == m }, "第 $i 行中段数应为 $n")
            assertTrue(s.contains(l) && s.contains(r), "第 $i 行缺少左右端")
            assertTrue(s.contains(rows[i].textMini), "第 $i 行缺正文")
            assertTrue(s.contains("create:hoverpanel"), "必须用面板字体")
        }
    }

    @Test
    fun `水平偏移改变标题字符串且正文仍在`() {
        val rows = listOf(TexturePanelLayout.RowInput("<gray>X</gray>", 20))
        val base = TexturePanelLayout.composeRows(rows, 0).single()
        val right = TexturePanelLayout.composeRows(rows, 30).single()
        val left = TexturePanelLayout.composeRows(rows, -30).single()
        assertTrue(base.contains("<gray>X</gray>"))
        assertTrue(right.contains("<gray>X</gray>") && right != base)
        assertTrue(left.contains("<gray>X</gray>") && left != base)
    }

    // ---------------------------------------------------------------- 配置解析

    @Test
    fun `hover 缺省为 shader 且 texture 偏移默认 0`() {
        val warn = ArrayList<String>()
        val s = HudSettings.parse(null, warn)
        // 默认模式已改为 shader；texture 段偏移仍按默认 0 解析（保留键位）
        assertEquals(HudSettings.Mode.SHADER, s.mode)
        assertEquals(0, s.textureOffsetX)
        assertEquals(0, s.textureOffsetY)
        assertTrue(warn.isEmpty())
    }

    @Test
    fun `hover texture 解析偏移 非法值回落并告警`() {
        val warn = ArrayList<String>()
        val s = HudSettings.parse(
            mapOf(
                "mode" to "texture",
                "texture" to mapOf("offset-x" to 42, "offset-y" to "-7"),
            ),
            warn,
        )
        assertEquals(HudSettings.Mode.TEXTURE, s.mode)
        assertEquals(42, s.textureOffsetX)
        assertEquals(-7, s.textureOffsetY)
        assertTrue(warn.isEmpty())

        val warn2 = ArrayList<String>()
        val bad = HudSettings.parse(
            mapOf("mode" to "texture", "texture" to mapOf("offset-x" to 99999, "offset-y" to "abc")),
            warn2,
        )
        assertEquals(0, bad.textureOffsetX)
        assertEquals(0, bad.textureOffsetY)
        assertEquals(2, warn2.size)
    }

    // ---------------------------------------------------------------- 资源：json + PNG 一致

    private val assetRoot = File("../craftengine/create/resourcepack/assets/create")

    @Suppress("UNCHECKED_CAST")
    private fun fontJson(): Map<String, Any?> {
        val f = File(assetRoot, "font/hoverpanel.json")
        assertTrue(f.isFile, "找不到 ${f.absolutePath}")
        val loaded = Yaml().load<Any?>(f.readText(Charsets.UTF_8))
        return loaded as? Map<String, Any?> ?: error("hoverpanel.json 不是对象")
    }

    @Test
    fun `字体 json 引用的 PNG 都存在且每格 advance 与常量吻合`() {
        val providers = fontJson()["providers"] as List<Map<String, Any?>>
        val bitmapProviders = providers.filter { it["type"] == "bitmap" }
        assertTrue(bitmapProviders.isNotEmpty())

        for (p in bitmapProviders) {
            val file = p["file"] as String
            val declaredHeight = (p["height"] as Number).toInt()
            val charsRows = p["chars"] as List<String>
            val png = File(assetRoot, "textures/" + file.substringAfter(':'))
            assertTrue(png.isFile, "缺 PNG：${png.absolutePath}")
            val img = assertNotNull(ImageIO.read(png), "无法读取 ${png.name}")
            val rows = charsRows.size
            val cols = charsRows.maxOf { it.length }
            assertEquals(0, img.width % cols, "${png.name} 宽度 ${img.width} 不能被列数 $cols 整除")
            assertEquals(0, img.height % rows, "${png.name} 高度 ${img.height} 不能被行数 $rows 整除")
            val tileW = img.width / cols
            val tileH = img.height / rows
            val rowChars = charsRows[0]
            val expect = when {
                file.contains("strip_") -> TexturePanelLayout.CAP_ADV // 三段条每格都是 9
                file.contains("icon_rpm") -> 8
                file.contains("icon_stress") -> 6
                file.contains("icon_ok") -> 8
                file.contains("icon_overload") -> 9
                file.contains("icon_goggles") -> 9
                else -> error("未知 glyph 资源：$file")
            }
            for (col in rowChars.indices) {
                val actualWidth = effectiveWidth(img, col * tileW, 0, tileW, tileH)
                val advance = Math.round(actualWidth * declaredHeight.toDouble() / tileH).toInt() + 1
                assertEquals(expect, advance, "${png.name} 第 $col 格 advance 应为 $expect，实际 $advance")
            }
        }
    }

    @Test
    fun `字体码位在本字体内唯一且不与其他 create 字体冲突`() {
        val providers = fontJson()["providers"] as List<Map<String, Any?>>
        val mine = HashSet<Int>()
        for (p in providers) {
            when (p["type"]) {
                "bitmap" -> for (row in p["chars"] as List<String>) for (c in row) {
                    assertTrue(mine.add(c.code), "本字体码位重复：${hex(c.code)}")
                }
                "space" -> for (k in (p["advances"] as Map<String, Any?>).keys) {
                    assertTrue(mine.add(k[0].code), "空格码位重复：$k")
                }
            }
        }
        // 与同 pack 其它字体（pointer.json 等）的 PUA 码位不能撞（空格 0x20 除外，各字体各有一份）
        val others = HashSet<Int>()
        File(assetRoot, "font").listFiles { f -> f.name.endsWith(".json") && f.name != "hoverpanel.json" }
            ?.forEach { f ->
                @Suppress("UNCHECKED_CAST")
                val root = Yaml().load<Any?>(f.readText(Charsets.UTF_8)) as? Map<String, Any?> ?: return@forEach
                val provs = root["providers"] as? List<Map<String, Any?>> ?: return@forEach
                for (p in provs) {
                    when (p["type"]) {
                        "bitmap" -> (p["chars"] as? List<String>)?.forEach { r -> r.forEach { others.add(it.code) } }
                        "space" -> (p["advances"] as? Map<String, Any?>)?.keys?.forEach { others.add(it[0].code) }
                    }
                }
            }
        val clash = mine.intersect(others).filter { it != 0x20 }
        assertTrue(clash.isEmpty(), "码位与其它字体冲突：" + clash.map { hex(it) })
    }

    // ---------------------------------------------------------------- 标题行：护目镜前缀图标

    @Test
    fun `标题行前缀图标是护目镜字形且不再是齿轮`() {
        val row = TexturePanelLayout.headerRow("<gray>动力学状态：</gray>", 40)
        // 前缀图标必须是护目镜位图字形
        assertEquals(TexturePanelLayout.ICON_GOGGLES, row.leadingIcon)
        // 正文里不再残留齿轮 `⚙`（由 leadingIcon 承担图标）
        assertTrue(!row.textMini.contains("\u2699"), "标题正文不应再带齿轮：${row.textMini}")
        // 护目镜不是其它任何正文图标，避免误用
        assertTrue(
            TexturePanelLayout.ICON_GOGGLES !in
                listOf(TexturePanelLayout.ICON_RPM, TexturePanelLayout.ICON_STRESS, TexturePanelLayout.ICON_OK, TexturePanelLayout.ICON_OVERLOAD),
        )
        // 前进量有定义（布局不会抛 NoSuchElement）
        assertEquals(9, TexturePanelLayout.iconAdvance(TexturePanelLayout.ICON_GOGGLES))
    }

    @Test
    fun `护目镜字形在 json 中指向 icon_goggles 且尺寸与其它 icon 一致`() {
        val providers = fontJson()["providers"] as List<Map<String, Any?>>
        val goggles = providers.firstOrNull {
            it["type"] == "bitmap" && (it["file"] as? String)?.contains("icon_goggles") == true
        } ?: error("hoverpanel.json 缺少 icon_goggles 位图字形")
        // 码位 = ICON_GOGGLES（唯一）、height/ascent 与其它 icon 一致
        val chars = (goggles["chars"] as List<String>).joinToString("")
        assertEquals(TexturePanelLayout.ICON_GOGGLES, chars.single())
        assertEquals(8, (goggles["height"] as Number).toInt())
        assertEquals(7, (goggles["ascent"] as Number).toInt())
        // PNG 存在于 textures/font/hoverpanel/
        val png = File(assetRoot, "textures/font/hoverpanel/icon_goggles.png")
        assertTrue(png.isFile, "缺 PNG：${png.absolutePath}")
    }

    @Test
    fun `标题行组装后护目镜字形落在面板字体段内`() {
        val rows = listOf(TexturePanelLayout.headerRow("<gray>动力学状态：</gray>", 40))
        val line = TexturePanelLayout.composeRows(rows, 0).single()
        // 护目镜字形必须出现在 <font:create:hoverpanel> 段内（位图字体才会被解析），且正文可见
        val fontEnd = line.indexOf("</font>")
        val gogglesAt = line.indexOf(TexturePanelLayout.ICON_GOGGLES)
        assertTrue(gogglesAt in 0 until fontEnd, "护目镜字形应在面板字体段内：$line")
        assertTrue(line.contains("动力学状态："), line)
    }

    // ---------------------------------------------------------------- 数据行：只留标题护目镜图标

    @Test
    fun `贴图模式只保留标题行护目镜图标 其余行无图标且行宽不含图标增量`() {
        val content = com.linmumua.mucreate.hover.LoreContent(
            title = "动力学状态",
            lines = listOf(
                "<gray>转速：</gray><color:#8FE3D2>64 RPM</color>",
                "<gray>应力容量：</gray><color:#4FC3F7>256 SU</color>",
            ),
            caption = "传动轴",
        )
        val renderer = TextureHudRenderer(
            provider = com.linmumua.mucreate.hover.LoreProvider { _, _, _, _ -> null },
        )
        val rows = renderer.buildRows(content, HudLore.Stress(demandSU = 300.0, capacitySU = 256.0))

        // 第 0 行标题：护目镜前缀图标（唯一保留的图标），无后缀
        assertEquals(TexturePanelLayout.ICON_GOGGLES, rows[0].leadingIcon)
        assertNull(rows[0].trailingIcon)

        // 其余数据行 / 网络行：前后都没有任何图标，行宽 = 纯文本宽度（不含图标前进量）
        for (r in rows.drop(1)) {
            assertNull(r.leadingIcon, "数据行不应有前缀图标：${r.textMini}")
            assertNull(r.trailingIcon, "数据行不应有后缀图标：${r.textMini}")
            assertEquals(r.textWidth, r.contentWidth, "数据行宽不应包含图标前进量：${r.textMini}")
        }

        // 组装后：不含任何被删图标码点，只保留护目镜
        val joined = TexturePanelLayout.composeRows(rows, 0).joinToString("")
        for (icon in listOf(
            TexturePanelLayout.ICON_RPM,
            TexturePanelLayout.ICON_STRESS,
            TexturePanelLayout.ICON_OK,
            TexturePanelLayout.ICON_OVERLOAD,
        )) {
            assertTrue(!joined.contains(icon.toString()), "贴图面板不应出现图标码点 0x${icon.code.toString(16)}")
        }
        assertTrue(joined.contains(TexturePanelLayout.ICON_GOGGLES.toString()), "贴图面板应保留标题行护目镜图标")
    }

    // ---------------------------------------------------------------- 圆角：条带四角

    @Test
    fun `面板四角圆角按档位生效且中段条保持直角`() {
        // 业务原因：参考图是圆角面板。顶条圆上两角、底条圆下两角、单行四角皆圆；
        // 中段条必须保持直角（负空格平铺时否则会出现波浪边）。圆角只切角，不能把整条挖空。
        fun alpha(file: String, x: Int, y: Int): Int {
            val img = assertNotNull(ImageIO.read(File(assetRoot, "textures/font/hoverpanel/$file")), "读不到 $file")
            return (img.getRGB(x, y) ushr 24) and 0xFF
        }
        val w = 23
        val h = 17
        // 顶条：上方两角透明（圆），底边保持不透明（与下方行衔接）
        assertEquals(0, alpha("strip_top.png", 0, 0), "顶条左上角应圆")
        assertEquals(0, alpha("strip_top.png", w, 0), "顶条右上角应圆")
        assertTrue(alpha("strip_top.png", 12, h) != 0, "顶条底边应保持直角（不切）")
        // 底条：下方两角透明，顶边不切
        assertEquals(0, alpha("strip_bottom.png", 0, h), "底条左下角应圆")
        assertEquals(0, alpha("strip_bottom.png", w, h), "底条右下角应圆")
        assertTrue(alpha("strip_bottom.png", 12, 0) != 0, "底条顶边应保持直角")
        // 单行条：四角皆圆
        for ((x, y) in listOf(0 to 0, w to 0, 0 to h, w to h)) {
            assertEquals(0, alpha("strip_only.png", x, y), "单行条角($x,$y)应圆")
        }
        // 中段条：四角保持直角（平铺用）
        assertTrue(alpha("strip_mid.png", 0, 0) != 0 && alpha("strip_mid.png", w, 0) != 0)
        // 圆角只切角，内部/边中点仍不透明
        assertTrue(alpha("strip_top.png", 12, 9) != 0)
        assertTrue(alpha("strip_top.png", 0, 9) != 0, "左边缘中点应不透明")
    }

    private fun effectiveWidth(img: java.awt.image.BufferedImage, left: Int, top: Int, width: Int, height: Int): Int {
        val hasAlpha = img.colorModel.hasAlpha()
        var right = -1
        for (y in top until top + height) {
            for (x in left + width - 1 downTo left) {
                if (!hasAlpha || ((img.getRGB(x, y) ushr 24) and 0xFF) != 0) {
                    right = maxOf(right, x - left)
                    break
                }
            }
        }
        return right + 1
    }

    private fun hex(code: Int) = "0x%04X".format(code)
}
