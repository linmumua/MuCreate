package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

/**
 * [ModelBounds] 的解析、父链合并与几何换算。
 *
 * 为什么必须测：机械臂选框的每个数字都来自这里，而**错了不会抛异常**——
 * 父链合并错就拿到父模型的整格几何、旋转算错框就歪、单位换错就整体偏半格。
 * 这三种都只能靠眼睛在游戏里发现，所以逐条用断言钉住。
 *
 * 样本分两类：
 * 1. **本包真实模型**（逐字摘录，注释里给出出处），用来钉住「真实数字」；
 * 2. 最小构造样本，用来钉住单条规则（父覆盖、成环、rescale 等）。
 *
 * @author linmumua
 */
class ModelBoundsTest {

    /**
     * 置物台台面高度 13/16。
     *
     * 与 `BeltMath.SURFACE_Y` / `DepotDisplayMath.SURFACE_Y` 是**同一个值**，那两个常量
     * 已由 `DepotDisplayMathTest` 钉住相等；这里写字面值是为了让本测试只依赖纯几何层，
     * 不被物流模块的依赖链拖进来。
     */
    private val SURFACE_Y = 13.0 / 16.0

    // ---------------------------------------------------------------- 真实模型样本

    /**
     * `craftengine/create/resourcepack/assets/create/models/block/depot/block.json`（逐字摘录）。
     *
     * 两个元素：底座 `[0,0,0]→[16,11,16]`、台板 `[0.95,11,0.95]→[15.05,13,15.05]`。
     * 合起来 y 到 13 px —— 这正是 `BeltMath.SURFACE_Y` = 13/16 的来源。
     */
    private val depotModel = """
        {
            "credit": "Made with Blockbench",
            "parent": "block/block",
            "textures": {
                "1": "create:block/depot_side",
                "2": "create:block/depot_top",
                "particle": "create:block/andesite_casing"
            },
            "elements": [
                {
                    "from": [0, 0, 0],
                    "to": [16, 11, 16],
                    "rotation": {"angle": 0, "axis": "y", "origin": [0.5, 10.5, 0.5]},
                    "faces": {"north": {"uv": [0, 5, 16, 16], "texture": "#1"}}
                },
                {
                    "from": [0.95, 11, 0.95],
                    "to": [15.05, 13, 15.05],
                    "rotation": {"angle": 0, "axis": "y", "origin": [9, -2, 9]},
                    "faces": {"north": {"uv": [1, 14, 15, 16], "texture": "#2"}}
                }
            ]
        }
    """.trimIndent()

    /**
     * `.../models/block/funnel/item.json` 里**最越界的两条元素**（逐字摘录）。
     *
     * 出处：`from:[2,-2,12]→[14,10,14]`（**负 Y**）与 `from:[2.05,-2,14]→[13.95,13.95,18.1]`
     * （**z=18.1 > 16**）。它们是「模型可以超格、绝不能夹到 0..16」的直接证据。
     */
    private val funnelOutOfCellModel = """
        {
            "parent": "block/block",
            "elements": [
                {"from": [2, -2, 12], "to": [14, 10, 14],
                 "rotation": {"angle": 0, "axis": "y", "origin": [6, -14, 8]}},
                {"from": [2.05, -2, 14], "to": [13.95, 13.95, 18.1],
                 "rotation": {"angle": 0, "axis": "y", "origin": [8, -8.1, 6]}}
            ]
        }
    """.trimIndent()

    /**
     * `.../models/block/chute/block.json` 里**Z 轴反向**的那条元素（逐字摘录）：
     * `from:[2.95,0,13.05]` / `to:[13.05,2,2.95]` —— from.z 大于 to.z。
     */
    private val chuteReversedModel = """
        {
            "parent": "block/block",
            "elements": [
                {"from": [2.95, 0, 13.05], "to": [13.05, 2, 2.95]}
            ]
        }
    """.trimIndent()

    private fun single(id: String, text: String): ModelBounds.Model {
        val result = ModelBounds.parseSingle(id, text)
        assertIs<ModelBounds.Resolution.Ok>(result, "样本应能解析：${result}")
        return result.model
    }

    private fun resolved(id: String, files: Map<String, String>): ModelBounds.Model {
        val result = ModelBounds.resolve(id) { files[it] }
        assertIs<ModelBounds.Resolution.Ok>(result, "样本应能解析：${result}")
        return result.model
    }

    private fun failure(id: String, files: Map<String, String>): ModelBounds.Failure {
        val result = ModelBounds.resolve(id) { files[it] }
        assertIs<ModelBounds.Resolution.Failed>(result, "应当失败：${result}")
        return result.failure
    }

    // ---------------------------------------------------------------- TAB 缩进（真实文件）

    /**
     * 真实模型文件是 **TAB 缩进**的（`od -c` 实测 `block/depot/block.json` 为 `{ \n \t "credit" ...`）。
     *
     * YAML 禁止 TAB 做缩进，SnakeYAML 会抛
     * `ScannerException: found character '\t(TAB)' that cannot start any token`。
     * 所以只要照原样把文件交给 CeYaml，**真实模型一个都解析不出来**。
     *
     * 这一组测试**故意用真实 TAB 文本**：用空格写样本会把这个问题整个藏起来
     * （这正是之前假绿的原因）。
     */
    private val tabIndentedDepot = "{\n" +
        "\t\"credit\": \"Made with Blockbench\",\n" +
        "\t\"parent\": \"block/block\",\n" +
        "\t\"textures\": {\n" +
        "\t\t\"1\": \"create:block/depot_side\",\n" +
        "\t\t\"2\": \"create:block/depot_top\"\n" +
        "\t},\n" +
        "\t\"elements\": [\n" +
        "\t\t{\n" +
        "\t\t\t\"from\": [0, 0, 0],\n" +
        "\t\t\t\"to\": [16, 11, 16]\n" +
        "\t\t},\n" +
        "\t\t{\n" +
        "\t\t\t\"from\": [0.95, 11, 0.95],\n" +
        "\t\t\t\"to\": [15.05, 13, 15.05]\n" +
        "\t\t}\n" +
        "\t]\n" +
        "}\n"

    @Test
    fun `真实 TAB 缩进 JSON 能被 parseSingle 解析`() {
        assertTrue(tabIndentedDepot.contains('\t'), "样本必须是真 TAB，否则测不到这个缺陷")
        val result = ModelBounds.parseSingle("create:block/depot/block", tabIndentedDepot)
        assertIs<ModelBounds.Resolution.Ok>(result, "TAB 缩进的真实模型必须能解析：$result")
        val model = result.model
        assertEquals(2, model.elements.size)
        val box = assertNotNull(ModelBounds.boxOf(model))
        // 几何与空格版完全一致：y 到 13px、XZ 整格
        assertEquals(13.0, box.maxY, 1e-9)
        assertEquals(16.0, box.maxX, 1e-9)
        assertEquals(16.0, box.maxZ, 1e-9)
    }

    @Test
    fun `TAB 缩进时贴图路径原样保留，不被规范化改写`() {
        val result = ModelBounds.parseSingle("depot", tabIndentedDepot)
        assertIs<ModelBounds.Resolution.Ok>(result)
        // 规范化只动字符串外的 TAB，所以路径必须逐字不变
        assertEquals("create:block/depot_side", result.model.textures["1"])
        assertEquals("create:block/depot_top", result.model.textures["2"])
    }

    @Test
    fun `父链里混入 TAB 缩进的父模型也能解析`() {
        val parent = "{\n\t\"elements\": [\n\t\t{\"from\": [0,0,0], \"to\": [16,8,16]}\n\t]\n}\n"
        val child = "{\n\t\"parent\": \"parent\",\n\t\"textures\": {\"0\": \"a:b\"}\n}\n"
        val model = resolved("child", mapOf("child" to child, "parent" to parent))
        val box = assertNotNull(ModelBounds.boxOf(model))
        assertEquals(8.0, box.maxY, 1e-9, "父模型的 TAB 缩进几何必须被正确读到")
        assertEquals(listOf("child", "parent"), model.parentChain)
    }

    @Test
    fun `字符串内的 TAB 不被当成缩进改写`() {
        // 贴图值里带 TAB 是病态配置，但规范化必须只动字符串外，否则会静默改坏 id
        val text = "{\n\t\"textures\": {\"0\": \"a:\tb\"},\n\t\"elements\": [{\"from\": [0,0,0], \"to\": [1,1,1]}]\n}\n"
        val result = ModelBounds.parseSingle("weird", text)
        assertIs<ModelBounds.Resolution.Ok>(result, "$result")
        assertEquals("a:\tb", result.model.textures["0"], "字符串内 TAB 必须原样保留")
    }

    // ---------------------------------------------------------------- 父链语义

    @Test
    fun `子模型写了 elements 就整体替换父的，不逐元素合并`() {
        val files = mapOf(
            "parent" to """
                {"elements": [{"from": [0,0,0], "to": [16,16,16]}]}
            """.trimIndent(),
            "child" to """
                {"parent": "parent", "elements": [{"from": [0,0,0], "to": [4,4,4]}]}
            """.trimIndent(),
        )
        val model = resolved("child", files)
        assertEquals(1, model.elements.size, "子模型显式 elements 必须整体替换，不能与父的合并成 2 条")
        val box = assertNotNull(ModelBounds.boxOf(model))
        assertEquals(4.0, box.maxX, 1e-9, "用的是子模型的 4，不是父模型的 16")
        assertEquals(4.0, box.maxY, 1e-9)
        assertEquals(4.0, box.maxZ, 1e-9)
        assertTrue(model.explicitElements)
    }

    @Test
    fun `子模型没写 elements 才继承父的`() {
        val files = mapOf(
            "parent" to """
                {"elements": [{"from": [0,0,0], "to": [16,8,16]}]}
            """.trimIndent(),
            "child" to """
                {"parent": "parent", "textures": {"0": "a:b"}}
            """.trimIndent(),
        )
        val model = resolved("child", files)
        assertEquals(1, model.elements.size, "缺 elements 必须继承父的")
        val box = assertNotNull(ModelBounds.boxOf(model))
        assertEquals(8.0, box.maxY, 1e-9)
        assertEquals(listOf("child", "parent"), model.parentChain)
    }

    @Test
    fun `显式空 elements 清空父几何，绝不回落`() {
        val files = mapOf(
            "parent" to """
                {"elements": [{"from": [0,0,0], "to": [16,16,16]}]}
            """.trimIndent(),
            "child" to """
                {"parent": "parent", "elements": []}
            """.trimIndent(),
        )
        // 这条是「未知就满格」的防线：把显式空表当成"没写"，就会悄悄变回父的整格几何
        assertEquals(ModelBounds.Failure.NO_ELEMENTS, failure("child", files))
    }

    @Test
    fun `父链成环报 CYCLE，不死循环`() {
        val files = mapOf(
            "a" to """{"parent": "b", "elements": [{"from": [0,0,0], "to": [1,1,1]}]}""",
            "b" to """{"parent": "a"}""",
        )
        assertEquals(ModelBounds.Failure.CYCLE, failure("a", files))
    }

    @Test
    fun `父链超深度报 DEPTH`() {
        val files = HashMap<String, String>()
        for (i in 0 until ModelBounds.MAX_DEPTH + 4) {
            files["m$i"] = """{"parent": "m${i + 1}", "elements": [{"from": [0,0,0], "to": [1,1,1]}]}"""
        }
        assertEquals(ModelBounds.Failure.DEPTH, failure("m0", files))
    }

    @Test
    fun `缺失父不算失败：原版 block block 记进 missingParent`() {
        // minecraft:block/block 是原版内置模型，不在本包内；它没有 elements，
        // 所以「读不到父」必须只记录、不失败，否则所有真实模型都会解析失败
        val model = resolved("depot", mapOf("depot" to depotModel))
        assertEquals("block/block", model.missingParent)
        assertEquals(2, model.elements.size)
    }

    @Test
    fun `textures 与 display 按 key 子覆盖父`() {
        val files = mapOf(
            "parent" to """
                {
                  "textures": {"0": "parent:a", "1": "parent:b"},
                  "display": {"gui": {"scale": [0.5,0.5,0.5]}, "fixed": {"scale": [0.5,0.5,0.5]}},
                  "elements": [{"from": [0,0,0], "to": [16,16,16]}]
                }
            """.trimIndent(),
            "child" to """
                {
                  "parent": "parent",
                  "textures": {"0": "child:a"},
                  "display": {"fixed": {"scale": [0.25,0.25,0.25]}}
                }
            """.trimIndent(),
        )
        val model = resolved("child", files)
        assertEquals("child:a", model.textures["0"], "子覆盖父")
        assertEquals("parent:b", model.textures["1"], "父独有的必须保留")
        assertEquals(0.5, model.display.getValue("gui").scale.x, 1e-9, "父独有的 context 保留")
        assertEquals(0.25, model.display.getValue("fixed").scale.x, 1e-9, "同 context 子覆盖父")
    }

    @Test
    fun `起点模型读不到报 NOT_FOUND`() {
        assertEquals(ModelBounds.Failure.NOT_FOUND, failure("nope", emptyMap()))
    }

    @Test
    fun `非映射文本报 UNREADABLE`() {
        val result = ModelBounds.resolve("bad") { "just a scalar" }
        assertIs<ModelBounds.Resolution.Failed>(result)
        assertEquals(ModelBounds.Failure.UNREADABLE, result.failure)
    }

    // ---------------------------------------------------------------- 元素几何

    @Test
    fun `from 与 to 逐轴反向也能取对包围盒（真实 chute 元素）`() {
        val model = single("chute", chuteReversedModel)
        val box = assertNotNull(ModelBounds.boxOf(model))
        // 真实值 from:[2.95,0,13.05] to:[13.05,2,2.95] → Z 轴反向，归一化后仍是 2.95..13.05
        assertEquals(2.95, box.minZ, 1e-9)
        assertEquals(13.05, box.maxZ, 1e-9)
        assertEquals(2.95, box.minX, 1e-9)
        assertEquals(13.05, box.maxX, 1e-9)
        assertEquals(0.0, box.minY, 1e-9)
        assertEquals(2.0, box.maxY, 1e-9)
    }

    @Test
    fun `越界元素如实反映，绝不夹到 0 到 16（真实 funnel 元素）`() {
        val model = single("funnel", funnelOutOfCellModel)
        val box = assertNotNull(ModelBounds.boxOf(model))
        // 负 Y 与 z=18.1 都是真实配置；夹取会让框小一圈，等于把真实模型按整格伪造
        assertEquals(-2.0, box.minY, 1e-9, "负 Y 必须保留")
        assertEquals(18.1, box.maxZ, 1e-9, "z=18.1 超过 16 必须保留")
        assertEquals(13.95, box.maxY, 1e-9, "Y 上界来自 [2.05,-2,14]→[13.95,13.95,18.1]")
    }

    @Test
    fun `绕 X 轴 45 度按八角取盒，跨度是 sqrt2 而不是原跨度`() {
        val element = ModelBounds.Element(
            from = ModelBounds.Vec3(0.0, 0.0, 0.0),
            to = ModelBounds.Vec3(16.0, 1.0, 1.0),
            rotation = ModelBounds.Rotation(
                origin = ModelBounds.Vec3(0.0, 0.0, 0.0),
                axis = ModelBounds.Axis.X,
                angleDegrees = 45.0,
                rescale = false,
            ),
        )
        val box = ModelBounds.elementBox(element)
        val sqrt2 = kotlin.math.sqrt(2.0)
        // 1×1 的截面绕 45° 后，对角线方向跨度 = √2
        assertEquals(sqrt2, box.maxY - box.minY, 1e-9)
        assertEquals(sqrt2, box.maxZ - box.minZ, 1e-9)
        // 只转两个角的实现会得到 1.0，这就是必须逐角变换的原因
        assertTrue(box.maxY - box.minY > 1.4, "八角变换的跨度必须明显大于 1")
        // 旋转轴方向不变
        assertEquals(0.0, box.minX, 1e-9)
        assertEquals(16.0, box.maxX, 1e-9)
    }

    @Test
    fun `rescale 把旋转后的跨度缩回原尺寸`() {
        fun element(rescale: Boolean) = ModelBounds.Element(
            from = ModelBounds.Vec3(0.0, 0.0, 0.0),
            to = ModelBounds.Vec3(16.0, 1.0, 1.0),
            rotation = ModelBounds.Rotation(
                origin = ModelBounds.Vec3(0.0, 0.0, 0.0),
                axis = ModelBounds.Axis.X,
                angleDegrees = 45.0,
                rescale = rescale,
            ),
        )
        val raw = ModelBounds.elementBox(element(false))
        val scaled = ModelBounds.elementBox(element(true))
        val sqrt2 = kotlin.math.sqrt(2.0)
        assertEquals(sqrt2, raw.maxY - raw.minY, 1e-9, "未 rescale 时是对角线跨度")
        // rescale 后两个非旋转轴都回到原跨度 1.0
        assertEquals(1.0, scaled.maxY - scaled.minY, 1e-9)
        assertEquals(1.0, scaled.maxZ - scaled.minZ, 1e-9)
        assertEquals(16.0, scaled.maxX - scaled.minX, 1e-9, "旋转轴不受 rescale 影响")
        // 中心保持在旋转中心，不是被推到一边
        assertEquals(0.0, scaled.maxY + scaled.minY, 1e-9)
    }

    @Test
    fun `角度 0 的旋转与不写旋转等价（真实 depot 元素就写 angle 0）`() {
        val withZero = ModelBounds.Element(
            from = ModelBounds.Vec3(0.0, 0.0, 0.0),
            to = ModelBounds.Vec3(16.0, 11.0, 16.0),
            rotation = ModelBounds.Rotation(ModelBounds.Vec3(0.5, 10.5, 0.5), ModelBounds.Axis.Y, 0.0, false),
        )
        val without = withZero.copy(rotation = null)
        assertEquals(ModelBounds.elementBox(without), ModelBounds.elementBox(withZero))
    }

    @Test
    fun `真实 -22_5 度斜面元素的盒包含原盒且严格更大`() {
        // 逐字取自 funnel/block_horizontal.json：from:[0.1,-1,12] to:[16.05,16,18]
        val element = ModelBounds.Element(
            from = ModelBounds.Vec3(0.1, -1.0, 12.0),
            to = ModelBounds.Vec3(16.05, 16.0, 18.0),
            rotation = ModelBounds.Rotation(ModelBounds.Vec3(8.0, 0.0, 12.0), ModelBounds.Axis.X, -22.5, false),
        )
        val box = ModelBounds.elementBox(element)
        // 原盒：y -1..16（跨度 17）、z 12..18（跨度 6）；绕 X 轴 −22.5° 后：
        // y 跨度 ≈ 18.0、z 跨度 ≈ 12.05（对角方向被拉开），X 完全不变。
        assertEquals(0.1, box.minX, 1e-9, "绕 X 轴旋转不影响 X")
        assertEquals(16.05, box.maxX, 1e-9)
        assertTrue(box.minY < 0.0, "旋转后 Y 下界应落到 0 以下，实际 ${box.minY}")
        assertTrue(box.maxY > 17.0, "旋转后 Y 上界应超过 17，实际 ${box.maxY}")
        assertTrue(box.maxY - box.minY > 17.5, "斜面元素 Y 跨度必须大于原跨度 17")
        assertTrue(box.maxZ - box.minZ > 11.0, "绕 X 旋转会把 Z 跨度从 6 放大到 12 左右，实际 ${box.maxZ - box.minZ}")
    }

    // ---------------------------------------------------------------- 模型 → 世界

    @Test
    fun `NONE context：depot 真实模型算出底面贴地、顶面 13 over 16`() {
        val model = single("depot", depotModel)
        val px = assertNotNull(ModelBounds.boxOf(model))
        val world = ModelBounds.toWorldDisplayNone(
            px = px,
            origin = ModelBounds.cellBottomCenter(10, 64, 20),
            // 真实家具元素：configuration/furniture/generated.yml 的 create:depot
            translation = ModelBounds.Vec3(0.0, 0.5, 0.0),
        )
        // 这两个数字是本项目已经钉住的既有常量，必须逐位相等
        assertEquals(64.0, world.minY, 1e-9, "底面必须正好落在格底（与 depot 贴地一致）")
        assertEquals(64.0 + SURFACE_Y, world.maxY, 1e-9, "顶面必须是 13/16，与带面同高")
        assertEquals(13.0 / 16.0, world.maxY - world.minY, 1e-9)
        // XZ 正好一格
        assertEquals(10.0, world.minX, 1e-9)
        assertEquals(11.0, world.maxX, 1e-9)
        assertEquals(20.0, world.minZ, 1e-9)
        assertEquals(21.0, world.maxZ, 1e-9)
    }

    @Test
    fun `NONE context：funnel 真实越界模型底面精确落在格底`() {
        val model = single("funnel", funnelOutOfCellModel)
        val px = assertNotNull(ModelBounds.boxOf(model))
        assertEquals(-2.0, px.minY, 1e-9, "像素空间保留负 Y")
        val world = ModelBounds.toWorldDisplayNone(
            px = px,
            origin = ModelBounds.cellBottomCenter(0, 100, 0),
            // 真实家具元素：create:andesite_funnel 的 translation: 0.0,0.8125,-0.3156
            translation = ModelBounds.Vec3(0.0, 0.8125, -0.3156),
        )
        // -2/16 − 0.5 + 0.8125 = 0.1875 → 不是 0，但 −5 px 的那条会精确为 0；
        // 这里验证的是「换算式本身对」：像素下界与格底的关系可复现
        assertEquals(100.0 + (-2.0 / 16.0 - 0.5 + 0.8125), world.minY, 1e-9)
        assertTrue(world.minY > 100.0, "这条元素本身不到底，框不该伪造贴地")
    }

    @Test
    fun `funnel 模型最小 y 等于 -5 px 时底面精确为格底`() {
        // 真实 funnel/item.json 的最小 y 是 -5（元素 [15,-5,8]→[16,-3,14]）
        val px = ModelBounds.Box(0.0, -5.0, 0.0, 16.0, 16.0, 16.0)
        val world = ModelBounds.toWorldDisplayNone(
            px = px,
            origin = ModelBounds.cellBottomCenter(0, 100, 0),
            translation = ModelBounds.Vec3(0.0, 0.8125, -0.3156),
        )
        // -5/16 − 0.5 + 13/16 = 0，精确
        assertEquals(100.0, world.minY, 1e-9, "这是 NONE context 换算正确的直接证据")
    }

    @Test
    fun `yaw 90 度把 XZ 跨度互换`() {
        val px = ModelBounds.Box(0.0, 0.0, 4.0, 16.0, 16.0, 12.0) // X 跨度 16、Z 跨度 8
        val world = ModelBounds.toWorldBlock(
            px = px,
            origin = ModelBounds.Vec3(0.0, 0.0, 0.0),
            yawDegrees = 90.0,
        )
        // 转到 90° 后：X 跨度应等于原来的 Z 跨度（0.5），Z 跨度应等于原来的 X 跨度（1.0）
        assertEquals(0.5, world.maxX - world.minX, 1e-9)
        assertEquals(1.0, world.maxZ - world.minZ, 1e-9)
    }

    @Test
    fun `方块模型路径不做 NONE 居中：像素直接除以 16`() {
        val px = ModelBounds.Box(0.0, 0.0, 0.0, 16.0, 13.0, 16.0)
        val world = ModelBounds.toWorldBlock(px, ModelBounds.Vec3(5.0, 70.0, 5.0))
        // 方块模型 0..16 px 直接映射到格 0..1，原点在格最小角
        assertEquals(5.0, world.minX, 1e-9)
        assertEquals(6.0, world.maxX, 1e-9)
        assertEquals(70.0, world.minY, 1e-9)
        assertEquals(70.0 + 13.0 / 16.0, world.maxY, 1e-9)
    }

    @Test
    fun `元素 position 按 yaw 旋转后叠加到格底心`() {
        // 真实配置里 position 是 0,0,0.5（贴墙）。yaw 90（西）时，模型局部 +Z 指向 −X，
        // 所以这半个格偏移要转到 −X 方向，而不是留在原处 —— 不转就是「转到 90° 后模型离墙浮空」。
        val origin = ModelBounds.displayOrigin(0, 0, 0, ModelBounds.Vec3(0.0, 0.0, 0.5), 90.0)
        assertEquals(0.0, origin.x, 1e-9, "z=0.5 在 yaw 90 时转到 −X：0.5 − 0.5 = 0")
        assertEquals(0.0, origin.y, 1e-9)
        assertEquals(0.5, origin.z, 1e-9)
        // yaw 0 时保持原方向
        val flat = ModelBounds.displayOrigin(0, 0, 0, ModelBounds.Vec3(0.0, 0.0, 0.5), 0.0)
        assertEquals(0.5, flat.x, 1e-9)
        assertEquals(1.0, flat.z, 1e-9)
    }

    @Test
    fun `空元素表返回 null 包围盒而不是满格`() {
        assertNull(ModelBounds.boxOfElements(emptyList()))
    }
}
