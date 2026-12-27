package com.linmumua.mucreate.hover

import com.linmumua.mucreate.placement.AimQuadrant.Corner
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 「准心指向箭头」着色器通道的契约测试。
 *
 * 这条通道的最大风险不是"算错"，而是**三份互相独立的文件必须逐位对齐**：
 *
 * ```
 * pointer.json 的 ascent  ←→  rendertype_text.vsh 的 const  ←→  ScreenPointer.kt 的常量
 * ```
 *
 * 三处任意一处被改动而其余不动，表现都是"箭头跑到屏幕外 / 完全看不见"——
 * 在游戏里既没有报错、也没有日志，肉眼只能看出"没有箭头"。所以这里把契约全部搬到编译期：
 *
 * 1. **ascent 的回环**：`ascentOf(0)` 必须等于写进 JSON 的字面值，且按 GLSL 的
 *    `int(pos.y) >> HEIGHT_BIT` 反解必须还原出 id = 0（[ScreenPointer.decodeMarkerId]
 *    是那段 GLSL 的 Kotlin 镜像）。
 * 2. **GLSL 常量 = Kotlin 常量**：直接从 `.vsh` 里正则抓 `const int ... = N;` 对拍，
 *    避免"改了 Java 侧忘了改 shader"。
 * 3. **不应误伤**：普通 GUI / 世界坐标范围内的 y 一律解不出标记 id
 *    （对应着色器的双层护栏）。
 * 4. **两个通道的内容形状**：`shader` 通道必须**恰好一个**字形且不含 space，
 *    `actionbar` 通道必须与旧行为逐字一致（回退是承诺，不是尽力而为）。
 *
 * @author linmumua
 */
class ScreenPointerShaderTest {

    // ---------------------------------------------------------------- ascent 编码

    /**
     * 方案公式与常量的自洽：`ascent = −(((id + 1024) << 13) + 4095 + y)`。
     *
     * 这条测试是 `-8392703` 这个"魔数"的唯一出处说明 —— 把公式写错（例如把 `shl 13`
     * 写成 `shl 12`、或漏掉 `+ 1024`）都会在这里立刻变红，而不是等进游戏才发现箭头不见。
     */
    @Test
    fun `ascent 常量符合方案公式`() {
        // id = 0, y = 0 → -(1024 * 8192 + 4095) = -8392703
        assertEquals(-8392703, ScreenPointer.MARKER_ASCENT)
        assertEquals(ScreenPointer.MARKER_ASCENT, ScreenPointer.ascentOf(ScreenPointer.MARKER_ID))
        // 常量本身也要能被公式复现
        assertEquals(
            -(((ScreenPointer.MARKER_ID + 1024) shl 13) + 4095),
            ScreenPointer.MARKER_ASCENT,
        )
    }

    /**
     * 回环：把 ascent 变成顶点 y（`pos.y = 载体基线 − ascent`），再反解必须回到 id = 0。
     *
     * 基线取 0 / 168 / 1012 / 2092 四档，分别对应 GUI 缩放 3 下的 240 高屏、以及
     * 高分辨率下 GUI 高度接近 2100 的极端情况 —— 编码窗是 13 位（±4096），
     * 超出窗才会出错，所以这里专门覆盖"窗口边缘附近还不能崩"。
     */
    @Test
    fun `ascent 能解码回 id`() {
        for (baseline in intArrayOf(0, 168, 1012, 2092)) {
            val positionY = baseline - ScreenPointer.MARKER_ASCENT
            assertEquals(
                ScreenPointer.MARKER_ID,
                ScreenPointer.decodeMarkerId(positionY),
                "baseline = $baseline",
            )
        }
    }

    /**
     * 魔数位与 id 段：`bit = y >> 13` 必须同时满足 `bit == id + 1024` 且 `bit10 == 1`。
     *
     * 着色器用 `((bit >> 10) & 1) == 1` 当"这是我们"的判据（护栏 2），
     * 用 `id = bit − 1024` 取布局 id。两者共用同一个 `+ 1024`，缺一不可：
     * 少掉它就会有很多普通 y 落进 id 段，把别的文本搬到准心上去。
     */
    @Test
    fun `魔数位与 id 段占位正确`() {
        val positionY = -ScreenPointer.MARKER_ASCENT
        val bit = positionY shr ScreenPointer.HEIGHT_BIT
        assertEquals(1 shl ScreenPointer.MAX_BIT, 1024, "魔数位基准是 1 << 10")
        assertEquals(ScreenPointer.MARKER_ID + (1 shl ScreenPointer.MAX_BIT), bit)
        assertEquals(1, (bit shr ScreenPointer.MAX_BIT) and 1)
    }

    /**
     * 护栏 1（`pos.y >= ui.y`）的语义：普通 GUI 文本与世界坐标都必须解不出标记 id。
     *
     * 覆盖范围取 `−2048..4096`：世界高度上限是 ±2048（`Position.y` 是世界的 Y），
     * GUI 文本的 y 不超过屏高（4K + GUI 缩放 1 时约 2160，这里取到 4096 留余量）。
     * 把 `+ 1024` 或 `+ 4095` 任一项去掉，就会有一整段 y 落进 id 段，这条会变红。
     */
    @Test
    fun `普通文本不会被误判成标记字形`() {
        for (y in -2048..4096) {
            assertNull(ScreenPointer.decodeMarkerId(y), "y = $y 不应被识别成标记字形")
        }
    }

    /**
     * float32 精度：编码后的 `Position.y` 必须落在 `< 2^24` 的可精确表示区间。
     *
     * 客户端把顶点位置当 `float` 上传；超过 2^24 之后最低位会被舍入，
     * `>> 13` 解出来的 id 就会漂。本项目 id 恒 0，这条测试守的是
     * "将来有人把 [ScreenPointer.MAX_SAFE_MARKER_ID] 往上调"时的边界。
     */
    @Test
    fun `编码后的顶点 y 落在 float32 精确区间`() {
        val smallest = -ScreenPointer.ascentOf(ScreenPointer.MARKER_ID)
        assertTrue(smallest < (1 shl 24), "id=0 的顶点 y=$smallest 超出 float32 精确区间")
        val largest = -ScreenPointer.ascentOf(ScreenPointer.MAX_SAFE_MARKER_ID, 4096)
        assertTrue(
            largest < (1 shl 24),
            "id=${ScreenPointer.MAX_SAFE_MARKER_ID} 的顶点 y=$largest 超出 float32 精确区间",
        )
    }

    // ---------------------------------------------------------------- 码位

    /**
     * 四个方向各有**独立**标记码位，且与旧的 `U+E000..U+E003` 完全不相交。
     *
     * 复用旧码位是不可能的：旧的 ascent 是 16 / 0（正常排版），标记需要 −8392703。
     * 同一个码位只能有一个 ascent，所以必须另开码位 —— 这条测试就是"别图省事去改旧码位"的护栏。
     */
    @Test
    fun `标记码位与旧码位不相交`() {
        val markers = ScreenPointer.Marker.entries.map { it.glyph }
        assertEquals(4, markers.size)
        assertEquals(4, markers.toSet().size, "四个方向的标记码位必须互不相同")
        assertTrue(markers.all { it.code in 0xE004..0xE007 }, "标记码位必须在 U+E004..U+E007")

        val legacy = ScreenPointer.Arrow.entries.map { it.glyph }
        assertEquals(4, legacy.toSet().size)
        assertTrue(markers.none { it in legacy }, "标记码位不能与旧箭头码位重合")
    }

    /**
     * [ScreenPointer.markerOf] 必须是四向双射：两个方向映射到同一字形会让箭头"指错方向"。
     *
     * 这种 bug 在游戏里表现为"明明该往右下指，却画了左下"，比看不见更难发现。
     */
    @Test
    fun `箭头朝向到标记字形是双射`() {
        val mapped = ScreenPointer.Arrow.entries.map { ScreenPointer.markerOf(it) }
        assertEquals(ScreenPointer.Marker.entries.toSet(), mapped.toSet())
        assertEquals(4, mapped.toSet().size)
        // 逐个方向对拍（不是只看集合大小）：when 分支写反时这条会定位到具体哪一支
        assertEquals(ScreenPointer.Marker.UP_LEFT, ScreenPointer.markerOf(ScreenPointer.Arrow.UP_LEFT))
        assertEquals(ScreenPointer.Marker.UP_RIGHT, ScreenPointer.markerOf(ScreenPointer.Arrow.UP_RIGHT))
        assertEquals(ScreenPointer.Marker.DOWN_LEFT, ScreenPointer.markerOf(ScreenPointer.Arrow.DOWN_LEFT))
        assertEquals(ScreenPointer.Marker.DOWN_RIGHT, ScreenPointer.markerOf(ScreenPointer.Arrow.DOWN_RIGHT))
    }

    // ---------------------------------------------------------------- 两个通道的内容

    /**
     * `shader` 通道只发**一个**字形，且必须是标记码位而非旧码位。
     *
     * 为什么"只能有一个字形"是硬约束：着色器把 x 归一化成 `pos.x −= 0.5 * ui.x`，
     * 它假定这一行**居中且只有一个字形**（此时四边形中心正好落在屏幕中线）。
     * 多一个 space 就会让箭头横向偏出 `space/2` 像素，而这个偏移不会报错。
     */
    @Test
    fun `shader 通道只发一个标记字形`() {
        val hud = sampleHud(ScreenPointer.Arrow.DOWN_LEFT)
        val component = ScreenPointer.component(hud, ScreenPointer.Mode.SHADER)
        val text = literal(component)
        assertEquals(1, text.length, "shader 通道不能带 space 前缀")
        assertEquals(ScreenPointer.Marker.DOWN_LEFT.glyph, text[0])
        // 标记码位不是 space 字符
        assertNull(ScreenPointer.advanceOf(text[0]))
        // 样式必须挂在组件上：漏掉 font 会退回默认字体 → 豆腐块（且不再被着色器搬到准心）
        assertEquals(ScreenPointer.FONT_KEY, component.style().font())
        assertEquals(NamedTextColor.WHITE, component.style().color())
    }

    /**
     * `actionbar` 通道逐字保持旧行为：`<space 前缀><旧箭头码位>`，且前缀 advance = 2 × pixels。
     *
     * 回退通道是**承诺**：资源包没加载时玩家必须还能看见箭头。把 [ScreenPointer.component]
     * 的默认参数改成 `mode`（跟随全局状态）或把 ActionBar 分支写坏，这条立刻变红。
     */
    @Test
    fun `actionbar 通道保持旧行为`() {
        val hud = sampleHud(ScreenPointer.Arrow.UP_RIGHT, pixels = 8)
        val explicit = literal(ScreenPointer.component(hud, ScreenPointer.Mode.ACTIONBAR))
        // 不显式传 mode 时必须等价于 ActionBar（默认参数是安全通道，不跟随全局可变状态）
        assertEquals(explicit, literal(ScreenPointer.component(hud)))

        assertEquals(hud.arrow.glyph, explicit.last(), "末尾必须是旧箭头码位")
        val prefix = explicit.dropLast(1)
        assertEquals(16, advanceSum(prefix), "前缀 advance 必须 = 2 × pixels = 16")
    }

    // ---------------------------------------------------------------- 回退条件

    /**
     * 回退矩阵：只有**确认失败**（[ScreenPointer.PackStatus.REJECTED]）才退回 ActionBar。
     *
     * 四格全测是刻意的。其中 `UNKNOWN` 那两格最容易被人"改保守"：
     * 把 UNKNOWN 当成不可用看起来很安全，实际后果是 —— 资源包由 CraftEngine 下发、
     * 服务端收不到状态事件，于是**这条通道在所有真实服务器上都不会生效**，功能等于没做。
     */
    @Test
    fun `只有确认拒绝才回退到 actionbar`() {
        val shader = ScreenPointer.Mode.SHADER
        val bar = ScreenPointer.Mode.ACTIONBAR
        assertEquals(ScreenPointer.Mode.SHADER, ScreenPointer.effectiveMode(shader, ScreenPointer.PackStatus.LOADED))
        // 收不到状态（CE 下发包的常态）：按可用处理，否则功能永远不会生效
        assertEquals(ScreenPointer.Mode.SHADER, ScreenPointer.effectiveMode(shader, ScreenPointer.PackStatus.UNKNOWN))
        // 明确被拒绝 / 下载失败：必须回退
        assertEquals(bar, ScreenPointer.effectiveMode(shader, ScreenPointer.PackStatus.REJECTED))
        // 本来就选了 actionbar → 任何状态都不升级
        assertEquals(bar, ScreenPointer.effectiveMode(bar, ScreenPointer.PackStatus.LOADED))
        assertEquals(bar, ScreenPointer.effectiveMode(bar, ScreenPointer.PackStatus.REJECTED))
    }

    /**
     * 配置解析：`shader` / `actionbar` 显式认，空 → 产品默认，垃圾输入 → 最保守的旧行为。
     *
     * 第四类（垃圾 → ActionBar）对应"配置写错时退回原行为"这条要求：
     * 写错的人不应该被悄悄塞进一个依赖资源包的新通道。
     */
    @Test
    fun `模式解析容错`() {
        assertEquals(ScreenPointer.Mode.SHADER, ScreenPointer.parseMode("shader"))
        assertEquals(ScreenPointer.Mode.SHADER, ScreenPointer.parseMode("  SHADER "))
        assertEquals(ScreenPointer.Mode.SHADER, ScreenPointer.parseMode("Shader"))
        assertEquals(ScreenPointer.Mode.ACTIONBAR, ScreenPointer.parseMode("actionbar"))
        // 没表态 → 产品默认（shader）
        assertEquals(ScreenPointer.DEFAULT_MODE, ScreenPointer.parseMode(null))
        assertEquals(ScreenPointer.DEFAULT_MODE, ScreenPointer.parseMode(""))
        // 写错 → 退回旧行为
        assertEquals(ScreenPointer.Mode.ACTIONBAR, ScreenPointer.parseMode("shaders"))
        assertEquals(ScreenPointer.Mode.ACTIONBAR, ScreenPointer.parseMode("true"))
    }

    // ---------------------------------------------------------------- 文件契约

    /**
     * `pointer.json` 必须含四条标记 provider 的两条（上行 + 下行），`ascent` 恰为 [ScreenPointer.MARKER_ASCENT]。
     *
     * 不做完整 JSON 解析：这里要钉住的只是"某个数字有没有写进文件"，
     * 用正则在测试里读文本足够，且失败信息直接给出找到的数字。
     */
    @Test
    fun `字体文件里的标记 ascent 与常量一致`() {
        val json = repoFile(FONT_JSON).readText(Charsets.UTF_8)
        assertEquals(
            2,
            Regex(""""ascent":\s*${ScreenPointer.MARKER_ASCENT}(?!\d)""").findAll(json).count(),
            "pointer.json 里应有两处 ascent = ${ScreenPointer.MARKER_ASCENT}（上行 + 下行各一条 provider）",
        )
        // 旧的两条 provider 不能被动过
        assertTrue(Regex(""""ascent":\s*16\b""").containsMatchIn(json), "旧的上行 provider（ascent 16）被改动了")
        assertTrue(Regex(""""ascent":\s*0\b""").containsMatchIn(json), "旧的下行 provider（ascent 0）被改动了")
        // 四个标记码位都要出现（JSON 里是字面的 \uXXXX 转义）
        for (marker in ScreenPointer.Marker.entries) {
            val escape = "\\u%04X".format(marker.glyph.code)
            assertTrue(json.contains(escape), "pointer.json 缺少标记码位 $escape")
        }
    }

    /**
     * `.vsh` 的常量必须与 Kotlin 侧的常量逐项相等，且三个 `#moj_import` 与两道护栏都在。
     *
     * 这是整条通道唯一能在编译期发现的"跨语言写错"：
     * - `HEIGHT_BIT` / `MAX_BIT` / `ADD_OFFSET` 与 Kotlin 不一致 → 编码解不出来；
     * - 少一个 include → 客户端编译 shader 失败，**整段文字渲染（含聊天、GUI）全部消失**；
     * - 少一道护栏 → 别的文本被搬到准心，或标记字形在屏幕外漏出来。
     */
    @Test
    fun `着色器文件与 Kotlin 常量一致`() {
        val vsh = repoFile(SHADER_VSH).readText(Charsets.UTF_8)

        assertEquals(ScreenPointer.HEIGHT_BIT, intConst(vsh, "HEIGHT_BIT"))
        assertEquals(ScreenPointer.MAX_BIT, intConst(vsh, "MAX_BIT"))
        assertEquals(ScreenPointer.ADD_OFFSET, intConst(vsh, "ADD_OFFSET"))

        for (include in listOf("<minecraft:fog.glsl>", "<minecraft:dynamictransforms.glsl>", "<minecraft:projection.glsl>")) {
            assertTrue(vsh.contains(include), "缺少原版 include：$include")
        }
        // 两道护栏 + GUI 判定
        assertTrue(vsh.contains("pos.y >= ui.y"), "缺少护栏 1（标记字形必须生在屏幕外）")
        assertTrue(vsh.contains("((bit >> MAX_BIT) & 1) == 1"), "缺少护栏 2（魔数位）")
        assertTrue(vsh.contains("ProjMat[3].x == -1.0"), "缺少 GUI 投影判定")
        // 位置目标必须做成可改的常量（实机需要微调）
        assertTrue(vsh.contains("TARGET_Y_RATIO"), "目标 y 比例必须抽成常量")
        assertTrue(vsh.contains("TARGET_Y_OFFSET"), "目标 y 微调量必须抽成常量")
        assertTrue(vsh.contains("TARGET_X_OFFSET"), "目标 x 微调量必须抽成常量")
    }

    // ---------------------------------------------------------------- 工具

    /** 只关心渲染输入的样例（几何字段固定）。 */
    private fun sampleHud(arrow: ScreenPointer.Arrow, pixels: Int = 0): ScreenPointer.Hud =
        ScreenPointer.Hud(
            world = "world",
            gearX = 12,
            gearY = 64,
            gearZ = -30,
            corner = Corner.NORTH_EAST,
            arrow = arrow,
            pixels = pixels,
        )

    /** 取纯文本组件的字面内容（本组件的两条通道都只产出一个文本组件）。 */
    private fun literal(component: Component): String =
        (component as? TextComponent)?.content()
            ?: error("component 不是纯文本组件，无法校验字面内容")

    /** 一段字符串里所有 space 字符的 advance 之和。 */
    private fun advanceSum(text: String): Int {
        var sum = 0
        for (ch in text) {
            val advance = ScreenPointer.advanceOf(ch) ?: error("非 space 字符: ${ch.code}")
            sum += advance
        }
        return sum
    }

    /** 从 `.vsh` 里抓 `const int NAME = N;` 的 N。抓不到就直接失败（说明常量被删/改名了）。 */
    private fun intConst(glsl: String, name: String): Int {
        val match = Regex("""const\s+int\s+$name\s*=\s*(-?\d+)\s*;""").find(glsl)
            ?: fail("着色器里找不到 const int $name")
        return match.groupValues[1].toInt()
    }

    /**
     * 定位仓库内的文件。
     *
     * 单测的工作目录是 `plugin/`，而上游资源在仓库根的 `craftengine/` 下，
     * 所以从 `user.dir` 逐级向上找「含 `craftengine/create/resourcepack` 的目录」。
     * 找不到就**失败**而不是跳过：这份测试保护的是跨文件契约，静默跳过等于没有保护。
     */
    private fun repoFile(relative: String): File {
        var dir: File = File(System.getProperty("user.dir")).absoluteFile
        for (ignored in 0 until 6) {
            if (File(dir, "craftengine/create/resourcepack").isDirectory) return File(dir, relative)
            dir = dir.parentFile ?: break
        }
        fail("找不到仓库根（应含 craftengine/create/resourcepack），user.dir = ${System.getProperty("user.dir")}")
    }

    /**
     * 对象初始化后的 [ScreenPointer.mode] 必须是**非空**的真实模式。
     *
     * 这条测的是 Kotlin 的一个静默陷阱：`mode` 的初始化器要经 [ScreenPointer.parseMode] 读
     * [ScreenPointer.DEFAULT_MODE]，如果 `DEFAULT_MODE` 被写到 `mode` 后面，
     * 对象初始化时读到的是 `null`，而 Kotlin 不会报错 —— 直到运行期第一次读 `mode` 才 NPE。
     * 单看类型声明一切正常，只有"真的读一次"才能发现。
     */
    @Test
    fun `模式字段初始化后不为空`() {
        // 不写 assertNotNull 是为了让失败信息直接指出"初始化顺序错了"
        assertNotNull(
            ScreenPointer.mode,
            "ScreenPointer.mode 为 null：DEFAULT_MODE 的声明顺序必须在 mode 之前",
        )
        assertTrue(
            ScreenPointer.mode in ScreenPointer.Mode.entries,
            "ScreenPointer.mode = ${ScreenPointer.mode} 不是合法模式",
        )
    }

    private companion object {
        const val FONT_JSON = "craftengine/create/resourcepack/assets/create/font/pointer.json"
        const val SHADER_VSH = "craftengine/create/resourcepack/assets/minecraft/shaders/core/rendertype_text.vsh"
    }
}
