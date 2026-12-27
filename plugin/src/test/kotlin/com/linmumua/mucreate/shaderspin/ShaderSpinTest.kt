package com.linmumua.mucreate.shaderspin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 客户端着色器自转的**离线**契约测试。
 *
 * 这些断言覆盖三类"改了就悄悄坏、跑起来却没人报错"的地方：
 * 1. **vanilla 保真**：`item.vsh` 是全服所有物品共用的核心着色器，我们只允许加一个 gate。
 *    这里拿 26.3 原版源码（`src/test/resources/shaders/vanilla-26.3-item.vsh`）逐行比对，
 *    确认原版 `main()` 的每一句都还在、只是把 `Position`/`Color` 换成了本地量。
 * 2. **转角数学**：着色器里的常量与服务端 `angleRadians()` 必须同一口径，否则"16 RPM"
 *    只是注释里的数字。
 * 3. **标记三方一致**：着色器的标记色、item model 的 constant tint、Kotlin 常量必须完全相同；
 *    错一个字节 gate 就永远不命中，画面表现为"齿轮不转"，而服务端毫无异常。
 *
 * @author linmumua
 */
class ShaderSpinTest {

    // ------------------------------------------------------------ vanilla 保真

    @Test
    fun `只允许加 gate 原版 main 的每一句都必须原样保留`() {
        val vanilla = vanillaShader()
        val ours = ourShader()

        // 原版 main 体：从 "void main() {" 到最后
        val body = vanilla.substringAfter("void main() {").substringBeforeLast("}")
        val expectedLines = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            // 唯一允许的三处替换：输入量换成 gate 算出的本地量
            .map {
                it.replace("vec4(Position, 1.0)", "vec4(position, 1.0)")
                    .replace("_distance(Position)", "_distance(position)")
                    .replace("Normal, Color)", "spinNormal, spinColor)")
            }
            .toList()

        val ourLines = ours.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var cursor = 0
        for (line in expectedLines) {
            val found = (cursor until ourLines.size).firstOrNull { ourLines[it] == line }
            assertNotNull(found, "原版语句在我们的 item.vsh 里丢了或被改了：$line")
            cursor = found + 1
        }
        // 顺序也必须保持（上面的 cursor 已保证递增），且不得出现第二个 main
        assertEquals(1, Regex("""void\s+main\s*\(\s*\)""").findAll(ours).count(), "全文只能有一个 void main()")
    }

    @Test
    fun `不得改动原版的 include 与顶点接口声明`() {
        val vanilla = vanillaShader()
        val ours = ourShader()
        for (line in vanilla.lineSequence().map { it.trim() }) {
            if (line.startsWith("#include <minecraft:") || line.startsWith("layout(location") ||
                line.startsWith("uniform sampler2D")
            ) {
                assertTrue(ours.contains(line), "原版声明被删掉了：$line")
            }
        }
        // 我们新增的唯一 include 必须是 Globals（GameTime 的来源），且只加这一条
        val added = ours.lineSequence().map { it.trim() }
            .filter { it.startsWith("#include <minecraft:") }
            .toSet() - vanilla.lineSequence().map { it.trim() }.filter { it.startsWith("#include <minecraft:") }.toSet()
        assertEquals(setOf("#include <minecraft:globals.glsl>"), added, "只允许新增 Globals include")
    }

    // ------------------------------------------------------------ 时间基与转角

    @Test
    fun `GameTime 是唯一时间源且只用于转角`() {
        val ours = ourShader()
        // 注释里会提到 GameTime，计数只看代码行
        val code = ours.lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertEquals(1, Regex("GameTime").findAll(code).count(), "GameTime 只应出现一次（转角那一句）")
        assertTrue(
            ours.contains("float angle = MC_SPIN_TAU * MC_SPIN_TURNS_PER_DAY * GameTime;"),
            "转角必须由 GameTime 驱动（服务端零发包的前提）",
        )
        // 不许引入别的"时间"通道（例如顶点色传时间、每帧改 UV）
        for (banned in listOf("UV1)", "Sampler2, UV2) * ", "Color.r * ")) {
            assertTrue(!code.contains(banned), "不得用其它顶点通道传时间：$banned")
        }
    }

    @Test
    fun `常量块的一天圈数与服务端数学一致`() {
        val declared = Regex("""MC_SPIN_TURNS_PER_DAY\s*=\s*([0-9.]+)""").find(ourShader())
            ?.groupValues?.get(1)?.toDouble()
        assertNotNull(declared, "着色器必须声明 MC_SPIN_TURNS_PER_DAY")
        assertEquals(ShaderSpinShader.turnsPerDay(ShaderSpinShader.DEFAULT_RPM), declared, 1.0e-9)
        // 16 RPM：一天 320 圈 = 115200°，整数圈 → GameTime 回绕时相位不跳
        assertEquals(320.0, declared, 1.0e-9)
        assertEquals(0.0, ShaderSpinShader.turnsPerDay(16.0) % 1.0, 1.0e-9)
    }

    @Test
    fun `半天的转角等于 160 圈`() {
        // GameTime 0.5 = 12000 tick = 600 秒；16 RPM = 16/60 圈/秒 → 160 圈
        val revolutions = ShaderSpinShader.angleRadians(16.0, 0.5) / ShaderSpinShader.TAU
        assertEquals(160.0, revolutions, 1.0e-9)
        // 一整天的相位回到原点（回绕无缝）
        assertEquals(0.0, ShaderSpinShader.angleRadiansWrapped(16.0, 1.0), 1.0e-9)
    }

    @Test
    fun `模型空间轴心与旋转轴取自齿轮几何本身`() {
        val ours = ourShader()
        // 齿轮模型（cogwheel.json）的几何中心是 (8,8,8)/16 = 0.5，轮面在 XZ 平面、轴沿 Y
        assertTrue(ours.contains("const vec2 MC_SPIN_PIVOT = vec2(0.5, 0.5);"), "轴心必须是模型中心 0.5")
        assertTrue(ours.contains("out3.x = MC_SPIN_PIVOT.x + d.x * c - d.y * s;"), "必须绕 Y 轴旋转 x")
        assertTrue(ours.contains("out3.z = MC_SPIN_PIVOT.y + d.x * s + d.y * c;"), "必须绕 Y 轴旋转 z")
        assertTrue(!ours.contains("out3.y ="), "不得旋转 y（那是轴的方向，转了会歪）")
    }

    // ------------------------------------------------------------ 标记隔离

    @Test
    fun `着色器标记色 与 item model 的 constant tint 与 Kotlin 常量三方一致`() {
        val shaderChannels = markerChannelsOf(ourShader())
        assertEquals(ShaderSpinShader.MARKER_CHANNELS, shaderChannels, "着色器标记色与 Kotlin 常量不一致")

        val itemDef = json(ourItemModelDef())
        val model = itemDef["model"] as Map<*, *>
        val tints = model["tints"] as List<*>
        val tint = tints.single() as Map<*, *>
        assertEquals("minecraft:constant", tint["type"])
        val value = (tint["value"] as Number).toInt()
        val rgb = value and 0xFFFFFF
        assertEquals(ShaderSpinShader.MARKER_RGB, rgb, "item model 的 tint 与标记色不一致")
        // 标记色不能是白色/黑色：否则未打标记的物品（顶点色为白）会被误伤
        assertTrue(rgb != 0xFFFFFF, "标记色不得是白色")
        assertTrue(rgb != 0, "标记色不得是黑色")
    }

    @Test
    fun `标记色必须是 sRGB 与线性转换下不变的颜色`() {
        // 顶点色若在管线里被转成线性，中间值会被改写 → gate 静默失效（齿轮不转，服务端无异常）。
        // 只有 0x00 / 0xFF 是 sRGB<->线性 转换的不动点，所以标记色每个通道只能取这两个值。
        for (ch in ShaderSpinShader.MARKER_CHANNELS) {
            assertTrue(ch == 0 || ch == 255, "标记色通道必须是 0 或 255（当前 $ch），否则线性转换后 gate 会失效")
        }
    }

    @Test
    fun `item model 的 tint 必须不透明`() {
        // tint 值是 ARGB。alpha=0 时 vertexColor.a=0，而 OIT_ITEM 流水线带 ALPHA_CUTOUT=0.1，
        // 片段会被直接 discard —— 表现为"齿轮完全看不见"，且服务端毫无异常。
        val value = ((json(ourItemModelDef())["model"] as Map<*, *>)["tints"] as List<*>)
            .single().let { (it as Map<*, *>)["value"] as Number }.toInt()
        val alpha = (value ushr 24) and 0xFF
        assertEquals(255, alpha, "tint 的 alpha 必须是 255（当前 0x${alpha.toString(16)}），否则齿轮会被 alpha 裁掉")
    }

    @Test
    fun `gate 只在颜色精确等于标记色时命中`() {
        val ours = ourShader()
        assertTrue(ours.contains("bool mucreate_spin_marked(vec4 color)"), "gate 必须是独立函数")
        assertTrue(
            ours.contains("return ivec3(round(color.rgb * 255.0)) == ivec3(round(MC_SPIN_MARKER * 255.0));"),
            "gate 必须按字节精确比较（浮点近似会把相邻颜色也命中）",
        )
        // 未命中时原样返回位置、且颜色沿用顶点色（= 原版行为）
        assertTrue(ours.contains("if (!mucreate_spin_marked(Color)) return position;"), "未命中必须原样返回")
        assertTrue(ours.contains("color = Color;"), "未命中时颜色必须仍是顶点色")
        // 命中时必须把标记色还原成白色，否则齿轮会被染成标记色
        assertTrue(ours.contains("color = vec4(1.0);"), "命中后必须把标记色还原为白色")
    }

    @Test
    fun `测试模型是生产齿轮几何的副本只多了 tintindex`() {
        val production = json(productionModel())
        val probe = json(probeModel())

        // 父模型 / 贴图 / 贴图尺寸与生产件完全一致（贴图与 display 变换都继承自父模型）
        assertEquals(production["parent"], probe["parent"], "必须继承同一个父模型")
        assertEquals(production["textures"], probe["textures"], "贴图映射必须与生产件一致")
        assertEquals(production["texture_size"], probe["texture_size"], "贴图尺寸必须与生产件一致")

        val prodElements = production["elements"] as List<*>
        val probeElements = probe["elements"] as List<*>
        assertEquals(prodElements.size, probeElements.size, "元素数量必须与生产件一致（不是另画一个平面齿轮）")

        var tintedFaces = 0
        for ((i, raw) in probeElements.withIndex()) {
            val element = raw as Map<*, *>
            val prodElement = prodElements[i] as Map<*, *>
            assertEquals(prodElement["from"], element["from"], "第 $i 个元素的 from 被改了")
            assertEquals(prodElement["to"], element["to"], "第 $i 个元素的 to 被改了")
            assertEquals(prodElement["rotation"], element["rotation"], "第 $i 个元素的 rotation 被改了")
            val faces = element["faces"] as Map<*, *>
            for ((faceName, rawFace) in faces) {
                val face = rawFace as Map<*, *>
                assertEquals(0.0, (face["tintindex"] as Number).toDouble(), "面 $faceName 必须带 tintindex: 0（否则拿不到标记色）")
                // 除 tintindex 外，UV/贴图/朝向必须与生产件逐字一致
                val prodFace = (prodElement["faces"] as Map<*, *>)[faceName] as Map<*, *>
                assertEquals(prodFace["uv"], face["uv"], "面 $faceName 的 uv 被改了")
                assertEquals(prodFace["texture"], face["texture"], "面 $faceName 的 texture 被改了")
                tintedFaces++
            }
        }
        assertEquals(42, tintedFaces, "齿轮共 42 个面，全部都要带 tintindex")

        // 轴心必须由几何自己算出来，而不是"看着差不多"：
        // Axis 元素在像素空间横跨 x/z 6..10、y 0..16，轮面元素以 (8,8,8) 为中心。
        // 物品模型烘焙进 0..1 的方块空间，所以模型中心 = 8/16 = 0.5，与着色器 MC_SPIN_PIVOT 一致。
        val axis = (probeElements.first() as Map<*, *>)
        val from = (axis["from"] as List<*>).map { (it as Number).toDouble() }
        val to = (axis["to"] as List<*>).map { (it as Number).toDouble() }
        val centerX = (from[0] + to[0]) / 2.0
        val centerZ = (from[2] + to[2]) / 2.0
        assertEquals(8.0, centerX, 1.0e-9, "轴心 x 必须是 8 像素")
        assertEquals(8.0, centerZ, 1.0e-9, "轴心 z 必须是 8 像素")
        assertEquals(0.5, centerX / 16.0, 1.0e-9, "8 像素 = 0.5 个方块（物品模型是 0..1 空间）")
        assertEquals(ShaderSpinShader.PIVOT, centerX / 16.0, 1.0e-9, "着色器轴心必须等于几何中心")
    }

    @Test
    fun `item model 定义指向测试模型而不是生产模型`() {
        val def = json(ourItemModelDef())
        val model = def["model"] as Map<*, *>
        assertEquals("minecraft:model", model["type"])
        assertEquals("create:block/mucreate_shaderspin_probe", model["model"])
        assertTrue(
            model["model"] != "create:block/cogwheel",
            "绝不能把 tint 加到生产模型上（会改变所有齿轮的颜色）",
        )
    }

    // ------------------------------------------------------------ 改转速只动常量块

    @Test
    fun `改转速只重写常量块其余字节不变`() {
        val ours = ourShader()
        val rpm8 = assertNotNull(ShaderSpinShader.rewrite(ours, 8.0))
        assertTrue(rpm8.contains("const float MC_SPIN_TURNS_PER_DAY = 160.0;"), "8 RPM 应为一天 160 圈")
        // 除常量块以外完全一致
        val before = ours.substringBefore(ShaderSpinShader.BEGIN) + ours.substringAfter(ShaderSpinShader.END)
        val after = rpm8.substringBefore(ShaderSpinShader.BEGIN) + rpm8.substringAfter(ShaderSpinShader.END)
        assertEquals(before, after, "改转速不得触碰常量块以外的任何字节")
        // 标记色不随转速变
        assertTrue(rpm8.contains("const vec3 MC_SPIN_MARKER = vec3(1.0, 0.0, 1.0);"))
        // 没有标记的文件一律不写（被换成别的着色器时不猜）
        assertEquals(null, ShaderSpinShader.rewrite("void main() {}", 16.0))
    }

    @Test
    fun `出厂资源包里的常量块等于默认转速生成的常量块`() {
        // 否则首次启动会被无谓改写一次 item.vsh，还要多一次 /ce reload
        val ours = ourShader()
        val block = ours.substring(ours.indexOf(ShaderSpinShader.BEGIN), ours.indexOf(ShaderSpinShader.END) + ShaderSpinShader.END.length)
        assertEquals(ShaderSpinShader.constBlock(ShaderSpinShader.DEFAULT_RPM), block)
    }

    @Test
    fun `改转速不会被误判成用户改动`() {
        // 与悬停面板同一套机制：常量块在比对前被抹掉，否则升级时会把自己改的转速当成
        // 「服主手改」而拒绝升级 item.vsh。
        val ours = ourShader()
        val rpm8 = assertNotNull(ShaderSpinShader.rewrite(ours, 8.0))
        val rel = com.linmumua.mucreate.resource.CeSelfManagedFiles.SPIN_SHADER
        assertEquals(
            com.linmumua.mucreate.resource.CeHashes.of(rel, ours.toByteArray(Charsets.UTF_8)),
            com.linmumua.mucreate.resource.CeHashes.of(rel, rpm8.toByteArray(Charsets.UTF_8)),
            "只有常量块不同时，归一化后的哈希必须相同",
        )
        // 常量块之外被改动仍然要算不同（不能借归一化覆盖别人的修改）
        val tampered = rpm8.replace("void main() {", "void main() { // tampered")
        assertTrue(
            com.linmumua.mucreate.resource.CeHashes.of(rel, ours.toByteArray(Charsets.UTF_8)) !=
                com.linmumua.mucreate.resource.CeHashes.of(rel, tampered.toByteArray(Charsets.UTF_8)),
            "常量块以外的改动必须判为不同",
        )
    }

    // ------------------------------------------------------------ 不得引入周期调度

    @Test
    fun `测试件不得注册任何周期性调度`() {
        // 这是本测试的核心主张：转起来之后服务端不再发包。引入 ticker 会让结论失效，
        // 因此把它钉死成断言（运行期证据见 /mucreate shaderspin info 的增量计数）。
        val source = File("src/main/kotlin/com/linmumua/mucreate/shaderspin/ShaderSpinProbe.kt")
        assertTrue(source.isFile, "找不到 ${source.absolutePath}")
        val text = source.readText(Charsets.UTF_8)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lineSequence().map { it.substringBefore("//") }.joinToString("\n")
        for (banned in listOf(
            "runLater", "runTaskTimer", "scheduleSyncRepeating", "scheduleSyncDelayed",
            "RegionDispatcher", "BukkitRunnable", "Ticker(", "spinAt(", "SpinLayerTicker",
        )) {
            assertTrue(!text.contains(banned), "测试件里不允许出现 $banned（会引入服务端周期性更新）")
        }
    }

    // ------------------------------------------------------------ 离线接口校验

    @Test
    fun `着色器源码必须是纯 ASCII`() {
        // 本项目已有先例：资源包里的着色器出问题会让 26.3 客户端**整包加载失败**，
        // 而 GLSL 源码按规范只允许 ASCII。非 ASCII 字符（比如中文注释）是最容易被无意引入的一种。
        val raw = File("../craftengine/create/resourcepack/assets/minecraft/shaders/core/item.vsh").readBytes()
        val offenders = raw.withIndex().filter { it.value > 127 }.take(5)
        assertTrue(offenders.isEmpty(), "着色器出现非 ASCII 字节（位置/值）：$offenders")
    }

    @Test
    fun `着色器结构自检 括号与条件指令必须配平`() {
        val ours = ourShader()
        val code = ours.lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
        assertEquals(
            code.count { it == '{' }, code.count { it == '}' },
            "花括号不配平：多一个或少一个都会让整包着色器编译失败",
        )
        assertEquals(code.count { it == '(' }, code.count { it == ')' }, "圆括号不配平")
        val open = Regex("""(?m)^\s*#(ifdef|ifndef|if)\b""").findAll(code).count()
        val close = Regex("""(?m)^\s*#endif\b""").findAll(code).count()
        assertEquals(open, close, "#ifdef/#ifndef 与 #endif 数量必须相等（26.3 原版 item.vsh 是 8 对）")
        // #else 的数量必须与原版一致：多一个就说明条件块被拆坏了
        val vanillaElse = vanillaShader().lineSequence().count { it.trim().startsWith("#else") }
        assertEquals(vanillaElse, code.lineSequence().count { it.trim().startsWith("#else") }, "#else 数量必须与原版一致")
        // 每一条 #include 都必须是 minecraft: 命名空间（26.3 用 #include，不是旧的 #moj_import）
        for (line in ours.lineSequence().map { it.trim() }.filter { it.startsWith("#include") }) {
            assertTrue(line.startsWith("#include <minecraft:"), "include 写法必须是 26.3 的 #include <minecraft:...>：$line")
        }
        assertTrue(!ours.contains("#moj_import"), "不得使用 1.21 时代的 #moj_import")
    }

    @Test
    fun `所有顶点输出在 main 里都被赋值`() {
        val ours = ourShader()
        val main = ours.substringAfter("void main() {")
        for (out in listOf(
            "gl_Position =", "vertexColor =", "texCoord0 =",
            "sphericalVertexDistance =", "cylindricalVertexDistance =",
            "lightMapColor =", "overlayColor =", "texCoordGlint =",
        )) {
            assertTrue(main.contains(out), "main 里缺少顶点输出赋值：$out（会导致链接失败或画面错乱）")
        }
        // 原版的三个顶点输入都必须被真正用到（gate 读 Color，光照读 Normal，旋转读 Position）
        for (input in listOf("Position", "Color", "Normal")) {
            assertTrue(ours.contains(input), "缺少对顶点输入 $input 的使用")
        }
    }

    // ------------------------------------------------------------ 读文件

    private fun ourShader(): String = readRepo(
        "../craftengine/create/resourcepack/assets/minecraft/shaders/core/item.vsh",
    )

    private fun vanillaShader(): String {
        val stream = javaClass.getResourceAsStream("/shaders/vanilla-26.3-item.vsh")
        assertNotNull(stream, "测试资源里缺少 vanilla-26.3-item.vsh（26.3 原版 item.vsh 基准）")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }.replace("\r\n", "\n")
    }

    private fun productionModel(): File =
        File("../craftengine/create/resourcepack/assets/create/models/block/cogwheel.json")

    private fun probeModel(): File =
        File("../craftengine/create/resourcepack/assets/create/models/block/mucreate_shaderspin_probe.json")

    private fun ourItemModelDef(): File =
        File("../craftengine/create/resourcepack/assets/create/items/${ShaderSpinShader.ITEM_MODEL}.json")

    private fun readRepo(path: String): String {
        val f = File(path)
        assertTrue(f.isFile, "找不到 ${f.absolutePath}")
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private fun json(file: File): Map<*, *> {
        assertTrue(file.isFile, "找不到 ${file.absolutePath}")
        val text = file.readText(Charsets.UTF_8)
        // 不引第三方 JSON 库：这里只需要读我们自己写的两份资源，用最小的手写解析风险更低
        return SimpleJson.parse(text) as Map<*, *>
    }

    /** 从着色器里读 `MC_SPIN_MARKER` 的三个字节值。 */
    private fun markerChannelsOf(shader: String): List<Int> {
        val m = Regex("""MC_SPIN_MARKER\s*=\s*vec3\(([0-9.]+),\s*([0-9.]+),\s*([0-9.]+)\)""").find(shader)
        assertNotNull(m, "着色器必须声明 MC_SPIN_MARKER")
        return m.groupValues.drop(1).map { Math.round(it.toDouble() * 255).toInt() }
    }
}

/**
 * 只够读本项目资源文件的最小 JSON 解析器（对象 / 数组 / 字符串 / 数字 / 布尔 / null）。
 *
 * 为什么不用 Jackson/Gson：本模块测试类路径上没有 JSON 库，为一个断言引一个依赖不值得；
 * 而要解析的文件都由本仓库生成，语法受控。
 */
internal object SimpleJson {

    fun parse(text: String): Any? {
        val p = Cursor(text)
        val value = p.value()
        p.skipWhitespace()
        require(p.eof()) { "JSON 尾部有多余内容：${text.substring(p.index).take(40)}" }
        return value
    }

    private class Cursor(val text: String) {
        var index = 0

        fun eof(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun expect(c: Char) {
            skipWhitespace()
            require(index < text.length && text[index] == c) { "位置 $index 期望 '$c'，实际 '${text.getOrNull(index)}'" }
            index++
        }

        fun value(): Any? {
            skipWhitespace()
            require(index < text.length) { "JSON 意外结束" }
            return when (val c = text[index]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) num() else error("位置 $index 非法字符 '$c'")
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, index)) { "位置 $index 期望 $word" }
            index += word.length
            return value
        }

        private fun obj(): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return out
            }
            while (true) {
                skipWhitespace()
                val key = str()
                expect(':')
                out[key] = value()
                skipWhitespace()
                when (text.getOrNull(index)) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return out
                    }
                    else -> error("位置 $index 期望 ',' 或 '}'")
                }
            }
        }

        private fun arr(): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return out
            }
            while (true) {
                out += value()
                skipWhitespace()
                when (text.getOrNull(index)) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return out
                    }
                    else -> error("位置 $index 期望 ',' 或 ']'")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                require(index < text.length) { "字符串未闭合" }
                val c = text[index++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        val e = text[index++]
                        when (e) {
                            '"', '\\', '/' -> sb.append(e)
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                sb.append(text.substring(index, index + 4).toInt(16).toChar())
                                index += 4
                            }
                            else -> error("非法转义 \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Double {
            val start = index
            if (text[index] == '-') index++
            while (index < text.length && (text[index].isDigit() || text[index] in ".eE+-")) index++
            return text.substring(start, index).toDouble()
        }
    }
}
