package com.linmumua.mucreate.hover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 悬停面板文案（Create 护目镜风格 MiniMessage）的格式化口径测试。
 *
 * 断言集中在「行里是否出现对应数值 / 单位 / 说明 / 颜色标签」，不锁死整串，
 * 这样服主改模板配色时测试仍成立，而口径变化（数值、单位、方向）会被抓到。
 *
 * @author linmumua
 */
class HoverTextTest {

    @Test
    fun `正转转速显示数值单位与正转后缀`() {
        val line = HoverText.rpmLine(64.0)
        assertTrue(line.contains("64"), line)
        assertTrue(line.contains("RPM"), line)
        assertTrue(line.contains("正转"), line)
        assertFalse(line.contains("反转"), line)
        // 转速值用醒目颜色（青绿）
        assertTrue(line.contains("<color:#8FE3D2>"), line)
        // 灰色说明
        assertTrue(line.contains("当前转速"), line)
    }

    @Test
    fun `反转转速显示绝对数值与反转后缀`() {
        val line = HoverText.rpmLine(-64.0)
        assertTrue(line.contains("64"), line)
        assertTrue(line.contains("反转"), line)
        assertFalse(line.contains("正转"), line)
        // 方向用后缀表达，数值本身不带负号
        assertFalse(line.contains("-"), "数值不应带负号: $line")
    }

    @Test
    fun `停转显示0且不带方向`() {
        val line = HoverText.rpmLine(0.0)
        assertTrue(line.contains("0"), line)
        assertTrue(line.contains("RPM"), line)
        assertFalse(line.contains("正转") || line.contains("反转"), line)
    }

    @Test
    fun `无求解记录null按停转显示0RPM`() {
        assertTrue(HoverText.rpmLine(null).contains("0"))
    }

    @Test
    fun `应力未接入`() {
        val line = HoverText.stressLine(null)
        assertTrue(line.contains("未接入"), line)
    }

    @Test
    fun `应力有值显示数值SU与青蓝色`() {
        val line = HoverText.stressLine(512.0)
        assertTrue(line.contains("512"), line)
        assertTrue(line.contains("SU"), line)
        assertTrue(line.contains("<color:#4FC3F7>"), line)
        assertTrue(line.contains("当前速度应力值"), line)
        assertFalse(line.contains("未接入"), line)
    }

    @Test
    fun `容量行显示容量数值与单位`() {
        val line = HoverText.capacityLine(256.0)
        assertTrue(line.contains("容量"), line)
        assertTrue(line.contains("256"), line)
        assertTrue(line.contains("SU"), line)
    }

    @Test
    fun `消耗行显示应力影响数值与单位`() {
        val line = HoverText.consumeLine(64.0)
        assertTrue(line.contains("应力影响"), line)
        assertTrue(line.contains("64"), line)
        assertTrue(line.contains("SU"), line)
    }

    @Test
    fun `占位块含橙色标题与多行灰色说明`() {
        val lines = HoverText.placeholderLines("机械手")
        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].contains("没有目标"))
        assertTrue(lines[0].contains("<color:#F5A623>"))
        assertTrue(lines[1].contains("机械手") && lines[1].contains("没有被分配任何目标"))
        assertTrue(lines[2].contains("机械手") && lines[2].contains("右键选取"))
    }

    @Test
    fun `compose 组装标题行与正文并按行换行`() {
        val content = LoreContent(
            title = HoverText.get("header.title"),
            lines = listOf(HoverText.rpmLine(32.0), HoverText.stressLine(48.0)),
            caption = "传动杆",
        )
        val mini = HoverText.compose(content)
        val rows = mini.split('\n')
        assertEquals(3, rows.size, mini)
        // 标题行：齿轮 + 动力学状态 + 暗灰 caption
        assertTrue(rows[0].contains("动力学状态"), rows[0])
        assertTrue(rows[0].contains(HoverText.get("header.icon")), rows[0])
        assertTrue(rows[0].contains("传动杆"), rows[0])
        assertTrue(rows[1].contains("32") && rows[1].contains("RPM"), rows[1])
        assertTrue(rows[2].contains("48") && rows[2].contains("SU"), rows[2])
    }

    @Test
    fun `compose 无 caption 时不留尾部占位`() {
        val content = LoreContent(
            title = HoverText.get("header.title"),
            lines = listOf(HoverText.rpmLine(32.0)),
            caption = null,
        )
        val header = HoverText.compose(content).split('\n')[0]
        assertTrue(header.contains("动力学状态："), header)
        assertFalse(header.contains("{caption}"), header)
    }

    @Test
    fun `护目镜物品id可读`() {
        assertTrue(HoverText.gogglesItemId().isNotBlank())
    }

    @Test
    fun `小数转速保留一位`() {
        assertTrue(HoverText.rpmLine(32.5).contains("32.5"))
    }

    @Test
    fun `数值格式化口径`() {
        assertEquals("32", HoverText.format(32.0))
        assertEquals("32.5", HoverText.format(32.5))
        assertEquals("0", HoverText.format(0.0))
    }
}
