package com.linmumua.mucreate.machine.logistics

import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kyori.adventure.text.Component

/**
 * [ArmModeDialogMath]：机械臂「分配方法」Dialog 面板的纯数据 / 纯函数。
 *
 * 钉住这些「改坏就静默出错」的点：
 * - **码位必须与 CE 配置一一对应**：插件发的是写死的字符，`configuration/images/armmode.yml` 里
 *   少一条 / 码位错了，客户端就只是「什么都不显示」，服务端没有任何报错可看 —— 这条只能靠测试抓；
 * - 三个盘的排列必须是「当前模式排第一」，其余按枚举顺序（原面板「左亮右暗」的语义）；
 * - 按钮文案必须能区分出当前模式（否则玩家不知道自己现在选的是哪个）；
 * - 每个模式都要有一句人话说明（玩家不该靠记忆区分「轮询 / 强制轮询」）；
 * - 模式没变就不写回（不刷存档、不做无意义重算）。
 *
 * 与 [ArmModeMathTest] 的分工：那个测 ArcMenu 回退路径的布局，这里测 Dialog 主路径的文案与字形。
 */
class ArmModeDialogMathTest {

    private val projectRoot = Paths.get("").toAbsolutePath().parent

    private val imagesYml = projectRoot.resolve("craftengine/create/configuration/images/armmode.yml")

    private val glyphDir = projectRoot.resolve("craftengine/create/resourcepack/assets/create/textures/font/armmode")

    // ---------------------------------------------------------------- 字形码位 vs CE 配置

    @Test
    fun `CE 图片配置存在且声明了同一个字体`() {
        assertTrue(imagesYml.exists(), "armmode 的 CE 图片配置必须存在：$imagesYml")
        val text = imagesYml.readText()
        assertTrue(text.contains("font: create:${ArmModeDialogMath.FONT_PATH}"), "字体 id 必须与 Kotlin 常量一致")
        // 码位写死（不能用自动分配），否则插件发出的字符与 CE 分配的字符对不上
        assertFalse(text.contains("codepoints:"), "码位必须固定，不能用 codepoints 自动分配")
    }

    @Test
    fun `十个码位在 CE 配置里全都存在`() {
        val text = imagesYml.readText()
        val expected = buildList {
            ArmMode.entries.forEach { add(ArmModeDialogMath.badgeChar(it, current = true)) }
            ArmMode.entries.forEach { add(ArmModeDialogMath.badgeChar(it, current = false)) }
            ArmMode.entries.forEach { add(ArmModeDialogMath.iconChar(it)) }
            add(ArmModeDialogMath.GLOW_CHAR)
        }
        assertEquals(10, expected.size)
        expected.forEach { char ->
            val hex = "\\u%04x".format(char.single().code)
            assertTrue(text.contains(hex), "CE 配置里缺少码位 $hex（插件会发出这个字符，缺了就什么都不显示）")
        }
    }

    @Test
    fun `码位互不重复且不撞调值面板`() {
        val all = buildList {
            ArmMode.entries.forEach { add(ArmModeDialogMath.badgeChar(it, current = true)) }
            ArmMode.entries.forEach { add(ArmModeDialogMath.badgeChar(it, current = false)) }
            ArmMode.entries.forEach { add(ArmModeDialogMath.iconChar(it)) }
            add(ArmModeDialogMath.GLOW_CHAR)
        }
        assertEquals(all.size, all.toSet().size, "码位不能重复：$all")
        // 调值面板（create:valuebox）占用 \uE200 / \uE201，机械臂这边从 \uE400 起，别撞上
        all.forEach { char ->
            assertTrue(char.single().code >= 0xE400, "机械臂码位应从 \\uE400 起：${char.single().code}")
        }
    }

    @Test
    fun `码位对应的 PNG 都真的在资源包里`() {
        // 码位对了但 PNG 没进包，客户端同样什么都不显示 —— 两者必须一起改
        assertTrue(glyphDir.exists(), "字形目录必须存在：$glyphDir")
        ArmMode.entries.forEach { mode ->
            val name = mode.name.lowercase()
            assertTrue(
                glyphDir.resolve("badge_current_$name.png").exists(),
                "缺当前模式盘面：badge_current_$name.png",
            )
            assertTrue(
                glyphDir.resolve("badge_idle_$name.png").exists(),
                "缺其余模式盘面：badge_idle_$name.png",
            )
            assertTrue(glyphDir.resolve("icon_$name.png").exists(), "缺模式图标：icon_$name.png")
        }
        assertTrue(glyphDir.resolve("glow.png").exists(), "缺面板柔光带：glow.png")
    }

    // ---------------------------------------------------------------- 正文

    @Test
    fun `三个盘按当前模式在前的顺序排列`() {
        val order = ArmModeDialogMath.badgeOrder(ArmMode.FORCED_ROUND_ROBIN)
        assertEquals(ArmMode.FORCED_ROUND_ROBIN, order.first(), "当前模式必须排第一（亮盘）")
        assertEquals(ArmMode.entries.size, order.size)
        assertEquals(ArmMode.entries.toSet(), order.toSet(), "三个盘一个都不能少，也不能重复")
        // 其余两个按枚举顺序，不随当前模式乱序
        assertEquals(listOf(ArmMode.ROUND_ROBIN, ArmMode.PREFER_FIRST), order.drop(1))
    }

    @Test
    fun `当前模式那一行同时有模式名与提示词`() {
        val line = ArmModeDialogMath.currentLine(ArmMode.PREFER_FIRST)
        assertTrue(line.contains(ArmMode.PREFER_FIRST.label), line)
        assertTrue(line.contains("当前模式"), line)
        // 主题色标签，不是手写十六进制
        assertTrue(line.contains("<#"), line)
    }

    // ---------------------------------------------------------------- 按钮

    @Test
    fun `当前模式的按钮带对勾，其余不带`() {
        val current = ArmMode.ROUND_ROBIN
        assertTrue(ArmModeDialogMath.buttonLabel(current, current).contains("✓"), "当前模式按钮应带对勾")
        ArmMode.entries.filter { it != current }.forEach {
            val label = ArmModeDialogMath.buttonLabel(it, current)
            assertFalse(label.contains("✓"), "非当前模式不该带对勾：$label")
            assertTrue(label.contains(it.label), label)
        }
    }

    @Test
    fun `每个模式都有说明，当前模式的说明标注已生效`() {
        ArmMode.entries.forEach { mode ->
            assertTrue(ArmModeDialogMath.description(mode).isNotBlank(), "模式 ${mode.name} 缺说明")
        }
        // 三个模式的说明必须各不相同（复制粘贴错会让玩家选错）
        val descriptions = ArmMode.entries.map { ArmModeDialogMath.description(it) }.toSet()
        assertEquals(ArmMode.entries.size, descriptions.size, "三个模式的说明不能重复：$descriptions")

        val current = ArmMode.FORCED_ROUND_ROBIN
        assertTrue(ArmModeDialogMath.tooltip(current, current).contains("已生效"))
        assertFalse(ArmModeDialogMath.tooltip(ArmMode.PREFER_FIRST, current).contains("已生效"))
    }

    @Test
    fun `点完的动作栏提示里带模式名`() {
        ArmMode.entries.forEach { mode ->
            val toast = ArmModeDialogMath.toast(mode)
            assertTrue(toast.contains(mode.label), toast)
            assertTrue(toast.contains("<#"), "动作栏提示要走主题色：$toast")
        }
    }

    // ---------------------------------------------------------------- 写回判定

    @Test
    fun `模式没变就不写回`() {
        ArmMode.entries.forEach { mode ->
            assertFalse(ArmModeDialogMath.isChanged(mode, mode), "同一个模式不该触发写回")
            ArmMode.entries.filter { it != mode }.forEach { other ->
                assertTrue(ArmModeDialogMath.isChanged(mode, other), "${mode.name} → ${other.name} 必须写回")
            }
        }
    }

    // ---------------------------------------------------------------- 尺寸

    @Test
    fun `按钮宽度与列数在 Paper 允许范围内`() {
        // Paper 的 ActionButton 宽度合法区间是 1..1024
        assertTrue(ArmModeDialogMath.BUTTON_WIDTH in 1..1024, "按钮宽度越界：${ArmModeDialogMath.BUTTON_WIDTH}")
        // 3 个模式 + 关闭 = 4 个按钮，2 列刚好两排
        assertTrue(ArmModeDialogMath.COLUMNS in 1..3, "列数越界：${ArmModeDialogMath.COLUMNS}")
        assertEquals(0, (ArmMode.entries.size + 1) % ArmModeDialogMath.COLUMNS, "按钮数应正好填满整排")
        // 正文一行要放下三个 32px 的盘
        assertTrue(ArmModeDialogMath.BODY_WIDTH >= 120, "正文宽度放不下三个盘：${ArmModeDialogMath.BODY_WIDTH}")
    }

    // ---------------------------------------------------------------- 字体隔离（方框缺字的回归测试）

    @Test
    fun `图标加文案的根不带位图字体`() {
        val title = ArmModeDialogMath.iconWithText(
            ArmModeDialogMath.iconChar(ArmMode.ROUND_ROBIN),
            Component.text("分配方法"),
        )
        // 根若带上 create:armmode，后面 append 的中文会继承过去 —— 这正是方框缺字的成因
        assertNull(title.style().font(), "根组件不能带字体，否则中文会继承位图字体")
        assertNotEquals(ArmModeDialogMath.GLYPH_FONT, title.style().font())
    }

    @Test
    fun `位图字体只落在图标上，中文钉回默认字体`() {
        ArmMode.entries.forEach { mode ->
            val label = Component.text(mode.label)
            val button = ArmModeDialogMath.iconWithText(ArmModeDialogMath.iconChar(mode), label)
            val children = button.children()
            assertEquals(3, children.size, "结构必须是 图标 + 空格 + 文案：$children")

            // 图标：唯一带位图字体的那一个
            assertEquals(ArmModeDialogMath.GLYPH_FONT, children[0].style().font(), "图标必须带 create:armmode")

            // 分隔空格与中文：都不能是位图字体
            assertEquals(ArmModeDialogMath.DEFAULT_FONT, children[1].style().font(), "分隔空格不能继承位图字体")
            assertEquals(ArmModeDialogMath.DEFAULT_FONT, children[2].style().font(), "中文必须钉回 minecraft:default")

            // 最关键的一条：中文里不能出现位图字体，否则客户端画方框
            assertNotEquals(ArmModeDialogMath.GLYPH_FONT, children[2].style().font())
        }
    }

    @Test
    fun `关闭按钮文案是纯文本，不带位图字体`() {
        // 关闭按钮本来就是同屏里显示正常的那个：它是纯文本，没有字形前缀
        val text = ArmModeDialogMath.closeText()
        assertTrue(text.contains(ArmModeDialogMath.CLOSE_LABEL), text)
        assertFalse(text.contains("<font", ignoreCase = true), "关闭按钮不该引用任何字体：$text")
        assertFalse(text.contains("\\uE4", ignoreCase = true), "关闭按钮不该带 PUA 字形：$text")
    }

    // ---------------------------------------------------------------- 回调距离护栏

    @Test
    fun `回调距离护栏按平方距离判定`() {
        val limit = ArmModeDialogMath.MAX_APPLY_DISTANCE
        assertTrue(ArmModeDialogMath.withinReach(0.0), "贴着机械臂必须允许写回")
        assertTrue(ArmModeDialogMath.withinReach(limit * limit), "正好在边界上应允许（<=）")
        assertFalse(ArmModeDialogMath.withinReach(limit * limit + 1e-6), "超出边界必须拒绝")
        // 玩家可以点开窗口后走开再点按钮，所以上限不能等于原版交互距离（约 4.5）
        assertTrue(limit > 4.5, "护栏要比原版交互距离宽松，避免贴边点击被误拒：$limit")
        assertTrue(limit <= 16.0, "护栏过宽就失去意义：$limit")
    }

    // ---------------------------------------------------------------- 关闭返回行为

    @Test
    fun `关闭文案不会和任何模式名撞车`() {
        // 关闭按钮与三个模式按钮同排，文案撞车会让玩家分不清「点哪个才是选模式」。
        // 关闭路径本身（onClose 只记日志、不写回）依赖 Bukkit，无法在纯单测里覆盖，
        // 由 ArmModeFeature.applyFromDialog 的早退 + onClose 不调 setArmMode 保证。
        ArmMode.entries.forEach { mode ->
            assertNotEquals(mode.label, ArmModeDialogMath.CLOSE_LABEL, "关闭文案不能等于模式名：${mode.label}")
            assertFalse(
                ArmModeDialogMath.CLOSE_LABEL.contains(mode.label),
                "关闭文案里不该夹模式名：${ArmModeDialogMath.CLOSE_LABEL}",
            )
        }
    }
}
