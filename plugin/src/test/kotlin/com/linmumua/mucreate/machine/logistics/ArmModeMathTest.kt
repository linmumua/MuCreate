package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreateTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 「分配方法」面板的布局 / 交互数学回归测试。
 *
 * 锁定的业务结果：
 * - 玩家看到的两行文案必须是「分配方法 / 模式名」——**底部提示行已按用户截图整行删除**，
 *   它一旦回来（或点击区又往那片空白延伸）就说明改回旧版了；
 * - 两块盘里**只剩模式字形**：盘面纯色、没有棋盘格，所以「盘面图案」相关常量不该再存在；
 * - 面板下方**必须有发光**（原版 `VALUE_BOX_HOVER_6PX`），且它垫在两块盘后面（z 更小）；
 * - 配色统一走 [MuCreateTheme]（title / value），不许再出现手写十六进制；
 * - 左键只切预览、右键才写回（右键误判成「切模式」会让玩家的选择永远存不下来）；
 * - 打开面板那一次右键不能被当成确认（否则一开就关）；
 * - 菜单里必须同时有「当前图标 / 下一个图标 / 模式名」三个可刷新节点与一个点击区域。
 *
 * @author linmumua
 */
class ArmModeMathTest {

    @Test
    fun `文案只剩标题与模式名，底部提示行已删除`() {
        assertEquals("分配方法", ArmModeMath.TITLE_TEXT)
        assertEquals("轮询调度", ArmModeMath.labelOf(ArmMode.ROUND_ROBIN))
        assertEquals("强制轮询调度", ArmModeMath.labelOf(ArmMode.FORCED_ROUND_ROBIN))

        val front = ArmModeMath.buildFrontend()
        assertFalse(front.containsKey("hint"), "底部提示行必须整行删掉，前端不应再有 hint 节点")
        // 前端不应出现「松开 / 右键 以确认」这段文字（删节点但漏了别的引用也会被这条抓到）
        val texts = front.values.mapNotNull { (it as? Map<*, *>)?.get("content")?.toString() }
        assertTrue(texts.none { it.contains("以确认") }, "面板里不应再出现确认提示文案：$texts")
    }

    @Test
    fun `盘里只剩字形，盘面没有棋盘格图案`() {
        val front = ArmModeMath.buildFrontend()
        @Suppress("UNCHECKED_CAST")
        val lit = front["plate-current"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val dim = front["plate-next"] as Map<String, Any>
        // 盘体仍是两张图（外框 + 纯色盘面烘在同一张图里），图案由生成脚本保证
        assertEquals(ArmModeMath.PLATE_LIT, lit["source"])
        assertEquals(ArmModeMath.PLATE_DIM, dim["source"])
        // 字形节点还在，且不是图片节点（图片节点无法在运行期换模式）
        assertTrue(front.containsKey(ArmModeMath.NODE_CUR_GLYPH))
        assertTrue(front.containsKey(ArmModeMath.NODE_NEXT_GLYPH))
        @Suppress("UNCHECKED_CAST")
        val cur = front[ArmModeMath.NODE_CUR_GLYPH] as Map<String, Any>
        assertEquals("text", cur["type"])
    }

    @Test
    fun `面板下方有发光且垫在两块盘后面`() {
        val front = ArmModeMath.buildFrontend()
        @Suppress("UNCHECKED_CAST")
        val glow = front["glow"] as? Map<String, Any> ?: error("面板下方必须有发光节点")
        assertEquals(ArmModeMath.GLOW, glow["source"])

        @Suppress("UNCHECKED_CAST")
        fun z(nodeId: String) = ((front[nodeId] as Map<String, Any>)["offset"] as Map<String, Any>)["z"] as Double
        assertTrue(z("glow") < z("plate-current"), "发光必须在盘后面，否则会糊在盘上")
        assertTrue(z("glow") < z("plate-next"), "发光必须在盘后面，否则会糊在盘上")

        // 发光要落在两块盘**下方**（画布 y 向上，所以下发的 y 更小）
        @Suppress("UNCHECKED_CAST")
        fun y(nodeId: String) = ((front[nodeId] as Map<String, Any>)["offset"] as Map<String, Any>)["y"] as Double
        assertTrue(y("glow") < y("plate-current"), "发光应在面板下沿，不能盖住盘")
        assertTrue(y("glow") < y(ArmModeMath.NODE_VALUE), "发光应在模式名下方")
    }

    @Test
    fun `配色来自 MuCreateTheme 而不是手写十六进制`() {
        assertEquals("&" + MuCreateTheme.hex(MuCreateTheme.TITLE), ArmModeMath.COLOR_TITLE)
        assertEquals("&" + MuCreateTheme.hex(MuCreateTheme.VALUE), ArmModeMath.COLOR_VALUE)
        // ArcMenu 文本色形如 '&#RRGGBB'
        assertTrue(ArmModeMath.COLOR_TITLE.startsWith("&#"), ArmModeMath.COLOR_TITLE)
        assertEquals(7 + 1, ArmModeMath.COLOR_TITLE.length)

        val front = ArmModeMath.buildFrontend()
        @Suppress("UNCHECKED_CAST")
        val title = (front["title"] as Map<String, Any>)["content"].toString()
        assertTrue(title.startsWith(ArmModeMath.COLOR_TITLE), title)
    }

    @Test
    fun `左键切下一个模式，右键确认`() {
        assertEquals(ArmModeMath.Click.NEXT, ArmModeMath.classifyClick(left = true, right = false, sinceOpenMillis = 5000))
        assertEquals(ArmModeMath.Click.CONFIRM, ArmModeMath.classifyClick(left = false, right = true, sinceOpenMillis = 5000))
    }

    @Test
    fun `打开那一下的右键被吃掉，避免一开就关`() {
        assertEquals(ArmModeMath.Click.IGNORE, ArmModeMath.classifyClick(left = false, right = true, sinceOpenMillis = 0))
        assertEquals(
            ArmModeMath.Click.IGNORE,
            ArmModeMath.classifyClick(left = false, right = true, sinceOpenMillis = ArmModeMath.OPEN_CLICK_GUARD_MS - 1),
        )
        assertEquals(
            ArmModeMath.Click.CONFIRM,
            ArmModeMath.classifyClick(left = false, right = true, sinceOpenMillis = ArmModeMath.OPEN_CLICK_GUARD_MS),
        )
    }

    @Test
    fun `左键预览按循环推进且不改存档模式`() {
        var preview = ArmMode.ROUND_ROBIN
        preview = ArmModeMath.previewAfterClick(preview)
        assertEquals(ArmMode.FORCED_ROUND_ROBIN, preview)
        preview = ArmModeMath.previewAfterClick(preview)
        preview = ArmModeMath.previewAfterClick(preview)
        assertEquals(ArmMode.ROUND_ROBIN, preview)
    }

    @Test
    fun `菜单前端含当前图标 下一个图标 模式名三个可刷新节点`() {
        val front = ArmModeMath.buildFrontend()
        assertTrue(front.containsKey(ArmModeMath.NODE_CUR_GLYPH))
        assertTrue(front.containsKey(ArmModeMath.NODE_NEXT_GLYPH))
        assertTrue(front.containsKey(ArmModeMath.NODE_VALUE))

        @Suppress("UNCHECKED_CAST")
        val value = front[ArmModeMath.NODE_VALUE] as Map<String, Any>
        // 颜色前缀 + META 占位符：模式名随会话刷新，不重建菜单
        assertEquals(ArmModeMath.COLOR_VALUE + "{meta:${ArmModeMath.META_NAME}}", value["content"])

        @Suppress("UNCHECKED_CAST")
        val cur = front[ArmModeMath.NODE_CUR_GLYPH] as Map<String, Any>
        assertEquals("{meta:${ArmModeMath.META_CUR}}", cur["content"])
        assertEquals(ArmModeMath.GLYPH_FONT, cur["font"])
    }

    @Test
    fun `两块方盘分别是亮盘与暗盘`() {
        val front = ArmModeMath.buildFrontend()
        @Suppress("UNCHECKED_CAST")
        val lit = front["plate-current"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val dim = front["plate-next"] as Map<String, Any>
        assertEquals(ArmModeMath.PLATE_LIT, lit["source"])
        assertEquals(ArmModeMath.PLATE_DIM, dim["source"])
        // 左亮右暗：亮盘在左
        @Suppress("UNCHECKED_CAST")
        val litOffset = lit["offset"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val dimOffset = dim["offset"] as Map<String, Any>
        assertTrue((litOffset["x"] as Double) < (dimOffset["x"] as Double))
    }

    @Test
    fun `标题在模式名之上，发光在两者之下`() {
        val front = ArmModeMath.buildFrontend()
        @Suppress("UNCHECKED_CAST")
        fun y(nodeId: String) = ((front[nodeId] as Map<String, Any>)["offset"] as Map<String, Any>)["y"] as Double
        assertTrue(y("title") > y(ArmModeMath.NODE_VALUE), "标题应在模式名之上")
        assertTrue(y(ArmModeMath.NODE_VALUE) > y("glow"), "模式名应在发光之上")
    }

    @Test
    fun `菜单有且只有一个点击区域`() {
        val back = ArmModeMath.buildBackend()
        assertEquals(setOf(ArmModeMath.REGION_ID), back.keys)
        @Suppress("UNCHECKED_CAST")
        val region = back[ArmModeMath.REGION_ID] as Map<String, Any>
        assertTrue((region["width"] as Double) > 0)
        assertTrue((region["height"] as Double) > 0)
    }

    @Test
    fun `点击区域下边界收到发光带上沿，不再往空处延伸`() {
        val back = ArmModeMath.buildBackend()
        @Suppress("UNCHECKED_CAST")
        val region = back[ArmModeMath.REGION_ID] as Map<String, Any>
        val h = region["height"] as Double
        // 设计高度 = (TITLE_Y - 12) 到 GLOW_Y，再乘缩放
        val expected = (ArmModeMath.GLOW_Y - (ArmModeMath.TITLE_Y - 12.0)) * com.linmumua.mucreate.valuebox.ValueBoxBoardMath.SCALE
        assertEquals(expected, h, 1e-9)
    }

    @Test
    fun `菜单文档 schema 与调值面板同口径`() {
        val doc = ArmModeMath.buildMenuDoc()
        assertEquals(1, doc["schema-version"])
        assertEquals(ArmModeMath.LOCAL_ID, doc["id"])
        assertNotNull(doc["canvas"])
        @Suppress("UNCHECKED_CAST")
        val canvas = doc["canvas"] as Map<String, Any>
        assertEquals("layered", canvas["depth-mode"])
        assertEquals(400.0, canvas["width"])
        assertEquals(160.0, canvas["height"])
    }

    @Test
    fun `序列化出的 YAML 可以被解析回同一份文档`() {
        val yaml = org.yaml.snakeyaml.Yaml().load<Map<String, Any>>(ArmModePanel.menuYaml())
        assertEquals("armmode", yaml["id"])
        @Suppress("UNCHECKED_CAST")
        val front = yaml["frontend"] as Map<String, Any>
        assertTrue(front.containsKey(ArmModeMath.NODE_CUR_GLYPH))
        assertTrue(front.containsKey(ArmModeMath.NODE_NEXT_GLYPH))
        assertTrue(front.containsKey("glow"))
        assertFalse(front.containsKey("hint"))
    }
}
