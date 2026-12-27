package com.linmumua.mucreate.config

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import kotlin.io.path.*

/**
 * 动力部件的 CE 家具只许显示**静态外壳**。
 *
 * 为什么：转动部分（轴、扇叶、钻头、搅拌头、磨盘内芯、整只轮子）由 模型 动画单独显示。
 * 如果 CE 的 item_display 也带着这些元素，玩家看到的就是"外壳里一根不转的轴 + 一根转动的轴"的重影。
 * 而手持物品要显示完整模型，所以家具必须经由独立的外壳承载物品（`create:<id>_casing`）引用外壳模型。
 *
 * 另一条约束：模型 的转轴由插件按 `GearAxis.of(点击面)` 决定（ground/ceiling → Y，wall → 墙面法线），
 * CE 外壳的旋转必须把外壳自己的原生轴转到同一方向，否则外壳和动画会错开 90°。
 *
 * @author linmumua
 */
@DisplayName("动力部件家具：外壳与动画不重影")
class KineticCasingCEConfigTest {

    private val projectRoot = Path("").toAbsolutePath().parent
    private val configRoot = projectRoot.resolve("craftengine/create/configuration")
    private val modelsRoot = projectRoot.resolve("craftengine/create/resourcepack/assets/create/models")

    /** 外壳件 → 外壳模型的原生轴（取自上游 blockstate 的无旋转变体）。"h" = 水平轴、只能正放。 */
    private val casings = mapOf(
        "encased_chain_drive" to "z",
        "adjustable_chain_gearshift" to "z",
        "clutch" to "y",
        "gearshift" to "y",
        "creative_motor" to "z",
        "encased_fan" to "y",
        "mechanical_drill" to "y",
        "mechanical_saw" to "z",
        "mechanical_mixer" to "y",
        "mechanical_press" to "h",
        "millstone" to "y",
        // 第 2 批
        "sequenced_gearshift" to "z",
        "mechanical_pump" to "y",
        "mechanical_bearing" to "y",
        "clockwork_bearing" to "y",
        "windmill_bearing" to "y",
        "deployer" to "z",
        "weighted_ejector" to "y",
        // 只能正放、轴随玩家朝向（GearType.horizontalByFacing）：h=原生 Z，hx=原生 X，hf=原生 Z 且正面朝玩家
        "rotation_speed_controller" to "h",
        "metal_girder_encased_shaft" to "h",
        "rope_pulley" to "h",
        "hose_pulley" to "hx",
        "elevator_pulley" to "hx",
        "mechanical_piston" to "h",
        "sticky_mechanical_piston" to "h",
        "speedometer" to "h",
        "stressometer" to "h",
        "mechanical_crafter" to "hf",
        // 第 1 阶段的 encased 变体（重影修复）：外壳 = 上游 blockstate 的方块模型，原生 Y
        "andesite_encased_cogwheel" to "y",
        "brass_encased_cogwheel" to "y",
        "andesite_encased_large_cogwheel" to "y",
        "brass_encased_large_cogwheel" to "y",
        "andesite_encased_shaft" to "y",
        "brass_encased_shaft" to "y",
    )

    /** 只能正放、背面/轴固定为 Y 的部件（与 GearType.fixedShaftDir 对应）：不许立起来、也不许贴墙。 */
    private val groundOnlyY = setOf("mechanical_mixer", "millstone", "weighted_ejector")

    /** 整只都在转的部件：CE 不能放任何展示元素。 */
    private val wholeRotors = listOf("water_wheel", "large_water_wheel", "flywheel", "crushing_wheel")

    /** 整个方块模型都在转、图标直接用 JSON 方块模型的部件（第 2 批）→ 允许的放置面。 */
    private val plainRotors = mapOf(
        "turntable" to setOf("ground"),
        "gantry_shaft" to setOf("ground", "wall", "ceiling"),
    )

    @Suppress("UNCHECKED_CAST")
    private fun section(file: String, key: String): Map<String, Map<String, Any?>> {
        val doc = Yaml().load<Map<String, Any?>>(configRoot.resolve(file).readText())
        return doc[key] as Map<String, Map<String, Any?>>
    }

    private val items by lazy { section("items/generated.yml", "items") }
    private val furniture by lazy { section("furniture/generated.yml", "furniture") }

    @Suppress("UNCHECKED_CAST")
    private fun variants(id: String): Map<String, Map<String, Any?>> {
        val f = furniture["create:$id"] ?: fail("缺少家具 create:$id")
        return f["variants"] as Map<String, Map<String, Any?>>
    }

    @Suppress("UNCHECKED_CAST")
    private fun elements(v: Map<String, Any?>): List<Map<String, Any?>> =
        (v["elements"] as List<Map<String, Any?>>?) ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun modelPathOf(itemId: String): String {
        val item = items[itemId] ?: fail("缺少物品 $itemId")
        val m = item["model"] as Map<String, Any?>
        // 物品模型可能是 minecraft:select（display_context 分流）：世界内（when=none）用外壳模型
        return (m["path"] as String?)
            ?: ((m["cases"] as List<Map<String, Any?>>).first { it["when"] == "none" }["model"] as Map<String, Any?>)["path"] as String
    }

    /** 读模型并沿 parent 链取第一份 elements（与 MC 的继承规则一致：子模型有 elements 就不看父模型）。 */
    /** 模型沿 parent 链合并后的贴图变量表（子模型覆盖父模型），用于把 `#side` 解析成真实贴图。 */
    private fun resolveTextures(path: String, depth: Int = 0): Map<String, String> {
        if (depth > 12) return emptyMap()
        val (ns, rest) = path.split(":", limit = 2).let { if (it.size == 2) it[0] to it[1] else "minecraft" to it[0] }
        if (ns != "create") return emptyMap()
        val file = modelsRoot.resolve("$rest.json")
        if (!file.exists()) return emptyMap()
        val json = JsonParser.parseString(file.readText()).asJsonObject
        val own = json.getAsJsonObject("textures")?.entrySet()?.associate { it.key to it.value.asString } ?: emptyMap()
        val parent = json.get("parent")?.asString
        return (parent?.let { resolveTextures(it, depth + 1) } ?: emptyMap()) + own
    }

    /** 这些贴图只出现在转动件上（轴承顶板、扇叶），外壳用到就是把转动件带进来了。 */
    private val rotatingTextures = setOf("create:block/bearing_top", "create:block/fan_blades")

    private fun hasRotatingTexture(e: JsonObject, tex: Map<String, String>): Boolean =
        e.getAsJsonObject("faces")?.entrySet()?.any { (_, f) ->
            var t = f.asJsonObject.get("texture")?.asString ?: return@any false
            repeat(8) { if (t.startsWith("#")) t = tex[t.removePrefix("#")] ?: t }
            t in rotatingTextures
        } ?: false

    private fun rotatingParts(path: String): List<JsonObject> {
        val tex = resolveTextures(path)
        return resolveElements(path).filter { isRotatingPart(it) || hasRotatingTexture(it, tex) }
    }

    private fun resolveElements(path: String, depth: Int = 0): List<JsonObject> {
        assertTrue(depth < 12, "parent 链过深：$path")
        val (ns, rest) = path.split(":", limit = 2).let { if (it.size == 2) it[0] to it[1] else "minecraft" to it[0] }
        if (ns != "create") return emptyList() // 原版父模型（block/block 等）不带几何
        val file = modelsRoot.resolve("$rest.json")
        assertTrue(file.exists(), "模型文件不存在：$file")
        val json = JsonParser.parseString(file.readText()).asJsonObject
        json.getAsJsonArray("elements")?.let { arr -> return arr.map { it.asJsonObject } }
        val parent = json.get("parent")?.asString ?: return emptyList()
        return resolveElements(parent, depth + 1)
    }

    /**
     * 判定一个元素是不是转动件：
     * 1. 名字命中轴/扇叶/钻头/搅拌头/磨盘内芯/齿轮（Create 建模的命名口径）；
     * 2. 或者是贯穿格心的细长杆（截面 ≤ 6、两轴都居中于 8、长 ≥ 8）—— 这是没名字的传动轴的几何特征。
     * 外壳的四角立柱（creative_motor）不居中、齿轮箱面板不细长，所以不会被误判。
     */
    private fun isRotatingPart(e: JsonObject): Boolean {
        val name = e.get("name")?.asString ?: ""
        // 注意不含 "Core"：齿轮箱/压机外壳的主体也叫 Core
        if (Regex("(?i)axis|axle|shaft|^fan$|propeller|^bit\\d|pole|mixer|^gear\\d*$|gearcase").containsMatchIn(name)) return true
        val from = e.getAsJsonArray("from").map { it.asDouble }
        val to = e.getAsJsonArray("to").map { it.asDouble }
        val size = (0..2).map { kotlin.math.abs(to[it] - from[it]) }
        val center = (0..2).map { (to[it] + from[it]) / 2 }
        for (long in 0..2) {
            val others = (0..2).filter { it != long }
            if (size[long] >= 8 && others.all { size[it] <= 6 && kotlin.math.abs(center[it] - 8) <= 0.5 }) return true
        }
        return false
    }

    @Test
    @DisplayName("判定器本身有效：旧的 item 模型（带轴/扇叶/钻头）会被判出转动件")
    fun detectorCatchesOldItemModels() {
        // 这些就是改动前家具 item_display 实际引用的模型；判定器若判不出，下面的断言就是空转
        val old = listOf(
            "create:block/clutch/item", "create:block/encased_fan/item", "create:block/mechanical_drill/item",
            "create:block/mechanical_mixer/item", "create:block/mechanical_press/item", "create:block/millstone/item",
            "create:block/encased_chain_drive/item", "create:block/creative_motor/item",
            // 第 2 批：轴承顶板（名为 Top，靠贴图 bearing_top 识别）、程序齿轮箱/活塞/仪表的轴
            "create:block/bearing/item", "create:block/sequenced_gearshift/item",
            "create:block/mechanical_piston/normal/item", "create:block/gauge/speedometer/item",
            // encased 变体的手持模型（外壳 + 齿轮 / 轴）
            "create:block/encased_cogwheel/item", "create:block/encased_large_cogwheel/item",
            "create:block/encased_shaft/item",
        )
        for (p in old) {
            assertTrue(rotatingParts(p).isNotEmpty(), "$p 含转动件却没被判出，判定器失效")
        }
    }

    @Test
    @DisplayName("所有外壳件：item_display 指向的模型不含转动件")
    fun casingDisplaysHaveNoRotatingParts() {
        for (id in casings.keys) {
            val vs = variants(id)
            assertTrue(vs.isNotEmpty(), "$id 没有变体")
            for ((anchor, v) in vs) {
                val els = elements(v)
                assertEquals(1, els.size, "$id/$anchor 应只有一个外壳展示元素")
                val carrier = els[0]["item"] as String
                val model = modelPathOf(carrier)
                val bad = rotatingParts(model)
                assertTrue(bad.isEmpty(), "$id/$anchor 的外壳 $model 仍含转动件 ${bad.map { it.get("name") ?: it.get("from") }}，会与 模型 动画重影")
            }
        }
    }

    @Test
    @DisplayName("玩家手持的物品仍是完整模型，外壳只给家具用")
    fun handItemKeepsFullModel() {
        for (id in casings.keys) {
            val hand = modelPathOf("create:$id")
            val carrier = elements(variants(id).getValue("ground"))[0]["item"] as String
            // mechanical_saw：自身物品模型就是外壳（锯片是动画贴图平面）；
            // metal_girder_encased_shaft：物品模型 = 钢梁外壳，轴本来就是 partial
            if (carrier == "create:$id") continue
            assertEquals("create:${id}_casing", carrier, "$id 的家具应引用专用外壳物品")
            assertNotEquals(hand, modelPathOf(carrier), "$id 手持模型与外壳模型相同，说明外壳没有被拆出来")
            assertNull(items[carrier]!!["behavior"], "$carrier 只是展示承载物，不应能被放置")
        }
    }

    /** 绕 X/Y/Z 的 90° 倍数欧拉旋转（CE rotation 的 XYZ 顺序：先 X 再 Y 再 Z）作用在单位轴上，返回结果轴名。 */
    private fun rotateAxis(axis: String, rot: String?): String {
        var v = when (axis) { "x" -> intArrayOf(1, 0, 0); "y" -> intArrayOf(0, 1, 0); else -> intArrayOf(0, 0, 1) }
        val angles = (rot ?: "0,0,0").split(",").map { it.trim().toDouble().toInt() }
        fun r(a: Int, i: Int, j: Int) {
            repeat(((a / 90) % 4 + 4) % 4) { val t = v[i]; v[i] = -v[j]; v[j] = t }
        }
        // 列向量左乘 Rz·Ry·Rx：先 X 后 Y 后 Z
        r(angles[0], 1, 2); r(angles[1], 2, 0); r(angles[2], 0, 1)
        return when { v[0] != 0 -> "x"; v[1] != 0 -> "y"; else -> "z" }
    }

    @Test
    @DisplayName("外壳的轴向与 GearAxis.of(点击面) 一致")
    fun casingAxisMatchesGearAxis() {
        // 变体 → 期望的外壳轴（家具局部坐标，wall 的 yaw 再把局部 Z 转到墙面法线）
        val expected = mapOf("ground" to "y", "ceiling" to "y", "wall" to "z")
        for ((id, native) in casings) {
            for ((anchor, v) in variants(id)) {
                val rot = elements(v)[0]["rotation"]?.toString()
                if (native.startsWith("h")) {
                    // 只能正放、轴随玩家朝向：家具 yaw = 玩家 yaw + 180，局部 Z 恒对准玩家朝向轴，
                    // 插件 horizontalClipFor 朝南北取 Z、朝东西取 X —— 外壳的原生水平轴必须转到局部 Z
                    assertEquals("ground", anchor, "$id 只能正放")
                    val nativeAxis = if (native == "hx") "x" else "z"
                    assertEquals("z", rotateAxis(nativeAxis, rot), "$id：外壳水平轴没对准玩家朝向，会和 模型 动画错开 90°")
                    assertEquals("y", rotateAxis("y", rot), "$id 不能被立起来")
                    continue
                }
                if (id in groundOnlyY) {
                    assertEquals("ground", anchor, "$id 在 Create 里只能正放（轴固定 Y）")
                }
                assertEquals(expected.getValue(anchor), rotateAxis(native, rot),
                    "$id/$anchor：原生轴 $native 经 rotation=$rot 后与 GearAxis.of 不一致，外壳会和 模型 动画错开 90°")
            }
        }
    }

    @Test
    @DisplayName("4 个整体转动部件：家具没有 item_display，只有碰撞箱，且能三向放置")
    fun wholeRotorsHaveNoDisplay() {
        for (id in wholeRotors) {
            val vs = variants(id)
            assertEquals(setOf("ground", "wall", "ceiling"), vs.keys, "$id 要能把轴摆成 X/Y/Z")
            for ((anchor, v) in vs) {
                assertTrue(elements(v).isEmpty(), "$id/$anchor 不应有展示元素：整只都在转，CE 再放一份就是重影")
                @Suppress("UNCHECKED_CAST")
                val boxes = v["hitboxes"] as List<Map<String, Any?>>
                val expectedBoxes = if (id == "large_water_wheel") 9 else 1
                assertEquals(expectedBoxes, boxes.size, "$id/$anchor 碰撞格数")
            }
        }
    }

    @Test
    @DisplayName("第 2 批整体转动部件（转盘、龙门轴）：家具没有 item_display")
    fun plainRotorsHaveNoDisplay() {
        for ((id, anchors) in plainRotors) {
            val vs = variants(id)
            assertEquals(anchors, vs.keys, "$id 的放置面")
            for ((anchor, v) in vs) {
                assertTrue(elements(v).isEmpty(), "$id/$anchor 不应有展示元素：整个模型都在转，CE 再放一份就是重影")
                @Suppress("UNCHECKED_CAST")
                assertEquals(1, (v["hitboxes"] as List<Any?>).size, "$id/$anchor 应保留 1×1 碰撞箱")
            }
        }
    }

    @Test
    @DisplayName("第 3 批：仪表外壳不含表头/指针/色条（由 模型 显示，CE 再放一份就是两层表盘）")
    fun gaugeCasingHasNoDial() {
        // 上游 GaugeRenderer 另渲的 partial：head（Gauge 面板/GaugeButton/GuageMetalBack）、dial、indicator
        val dialParts = setOf("Gauge", "GaugeButton", "GuageMetalBack", "GaugeDial", "GaugeColorBar")
        // 判定器有效：手持物品模型里确实有这些元素
        val hand = resolveElements(modelPathOf("create:speedometer")).mapNotNull { it.get("name")?.asString }
        assertTrue(hand.any { it in dialParts }, "speedometer 手持模型应含表盘（判定器失效或手持模型被换成了外壳）")
        for (id in listOf("speedometer", "stressometer")) {
            for ((anchor, v) in variants(id)) {
                val model = modelPathOf(elements(v)[0]["item"] as String)
                val names = resolveElements(model).mapNotNull { it.get("name")?.asString }
                val dup = names.filter { it in dialParts }
                assertTrue(dup.isEmpty(), "$id/$anchor 外壳 $model 含表盘元素 $dup，会与 模型 的表盘重叠")
            }
        }
    }

    /** 手写家具文件（components.yml / hand_crank.yml）里的传动件。 */
    @Suppress("UNCHECKED_CAST")
    private val handwritten: Map<String, Map<String, Any?>> by lazy {
        listOf("furniture/components.yml", "furniture/hand_crank.yml").flatMap { f ->
            (Yaml().load<Map<String, Any?>>(configRoot.resolve(f).readText())["furniture"] as Map<String, Map<String, Any?>>).entries
        }.associate { it.key to it.value }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handwrittenVariants(id: String): Map<String, Map<String, Any?>> =
        (handwritten["create:$id"] ?: fail("缺少手写家具 create:$id"))["variants"] as Map<String, Map<String, Any?>>

    @Test
    @DisplayName("重影修复：整只都在转的齿轮 / 传动杆 / 曲柄，家具没有 item_display")
    fun handwrittenRotorsHaveNoDisplay() {
        // 模型 的 spin 骨骼里就是整颗齿轮 / 整根轴 / 整只曲柄；CE 再放一份 = 用户实测到的重影
        for (id in listOf("cogwheel", "large_cogwheel", "shaft", "hand_crank")) {
            val vs = handwrittenVariants(id)
            assertEquals(setOf("ground", "wall", "ceiling"), vs.keys, "$id 三向放置不能因为去掉元素而丢")
            for ((anchor, v) in vs) {
                assertTrue(elements(v).isEmpty(), "$id/$anchor 仍有展示元素，会与 模型 的转动模型重影")
                @Suppress("UNCHECKED_CAST")
                assertEquals(1, (v["hitboxes"] as List<Any?>).size, "$id/$anchor 碰撞箱要保留，否则踩不到、点不到")
            }
        }
    }

    @Test
    @DisplayName("重影修复：齿轮箱与 encased 变体只显示静态外壳")
    fun encasedShowCasingOnly() {
        // 齿轮箱：手写文件，item_display 指向的模型必须是不含轴的外壳（上游 gearbox/block）
        for ((anchor, v) in handwrittenVariants("gearbox")) {
            val els = elements(v)
            assertEquals(1, els.size, "gearbox/$anchor 应只有一个外壳元素")
            assertEquals("create:gearbox", els[0]["item"])
            @Suppress("UNCHECKED_CAST")
            // 物品模型是 select：世界内（display_context=none）用外壳，GUI/手持用完整 item 模型
            val m = section("items/components.yml", "items")["create:gearbox"]!!["model"] as Map<String, Any?>
            val model = (m["path"] as String?)
                ?: ((m["cases"] as List<Map<String, Any?>>).first { it["when"] == "none" }["model"] as Map<String, Any?>)["path"] as String
            val bad = rotatingParts(model)
            assertTrue(bad.isEmpty(), "gearbox 外壳 $model 含转动件 ${bad.map { it.get("name") }}")
        }
        // encased 变体：家具必须经由 _casing 承载物品引用上游静态方块模型，不能再用手持的 item.json
        // metal_girder_encased_shaft 不在此列：它的手持模型本身就是钢梁外壳（轴是 partial），直接用自身物品
        for (id in casings.keys.filter { it.startsWith("andesite_encased_") || it.startsWith("brass_encased_") }) {
            for ((anchor, v) in variants(id)) {
                val carrier = elements(v).single()["item"] as String
                assertEquals("create:${id}_casing", carrier, "$id/$anchor 应引用外壳承载物品")
                assertFalse(modelPathOf(carrier).endsWith("/item") || "/item_" in modelPathOf(carrier),
                    "$id/$anchor 外壳不能是手持模型 ${modelPathOf(carrier)}（里面带着齿轮 / 轴）")
            }
        }
    }

    /** 手写的 5 个第 1 阶段传动件（blocks/components.yml）。 */
    private val handwrittenKinetic = listOf("cogwheel", "large_cogwheel", "shaft", "gearbox", "hand_crank")

    @Test
    @DisplayName("所有传动件放下后是 CE 透明方块：完整碰撞、客户端空模型、不遮挡、掉自身")
    fun kineticPartsAreTransparentBlocks() {
        // 为什么：画面全交给 模型。若方块挂了可见模型，就又回到"一份不转 + 一份转"的重影；
        // 若遮挡开关为 true，相邻方块的面会被剔除，透过透明方块能看到虚空。
        // 物品必须是 block_item 指向同 id 方块：插件按 create:<id> 方块 id 识别部件。
        val genBlocks = section("blocks/generated.yml", "blocks")
        val handBlocks = section("blocks/components.yml", "blocks")
        val handItems = section("items/components.yml", "items")
        val ids = casings.keys + wholeRotors + plainRotors.keys + handwrittenKinetic
        for (id in ids) {
            val hand = id in handwrittenKinetic
            val block = (if (hand) handBlocks else genBlocks)["create:$id"] ?: fail("缺少方块 create:$id")
            @Suppress("UNCHECKED_CAST")
            val state = block["state"] as Map<String, Any?>
            assertEquals(mapOf("type" to "non_tintable_leaves", "id" to "transparent"), state["auto_state"],
                "$id 应占用 non_tintable_leaves[id=transparent] 状态")
            assertEquals(true, state["transparent"], "$id 方块客户端模型必须为空（transparent: true）")
            assertFalse("model" in state, "$id 方块不能再挂可见模型")
            @Suppress("UNCHECKED_CAST")
            val s = block["settings"] as Map<String, Any?>
            for (k in listOf("is_suffocating", "is_view_blocking", "can_occlude"))
                assertEquals(false, s[k], "$id 的 $k 必须为 false")
            assertEquals("create:$id", s["item"], "$id 方块的掉落/拾取物品应是自身")
            @Suppress("UNCHECKED_CAST")
            assertEquals("default:loot_table/self", (block["loot"] as Map<String, Any?>)["template"], "$id 应掉落自身")
            @Suppress("UNCHECKED_CAST")
            val behavior = (if (hand) handItems else items)["create:$id"]!!["behavior"] as Map<String, Any?>
            assertEquals("block_item", behavior["type"], "$id 物品应放置方块而非家具")
            assertEquals("create:$id", behavior["block"], "$id 物品应指向同 id 方块")
        }
    }

    @Test
    @DisplayName("外壳承载物品仍然保留（含手写的 gearbox_casing），且不能被玩家放置")
    fun casingItemsKept() {
        val handItems = section("items/components.yml", "items")
        val expected = casings.keys.filter { it != "mechanical_saw" && it != "metal_girder_encased_shaft" }
        for (id in expected) {
            val it = items["create:${id}_casing"] ?: fail("缺少外壳物品 create:${id}_casing")
            assertFalse("behavior" in it, "create:${id}_casing 只给展示用，不能带放置行为")
        }
        val gb = handItems["create:gearbox_casing"] ?: fail("缺少 create:gearbox_casing")
        assertFalse("behavior" in gb, "create:gearbox_casing 不能带放置行为")
    }

    @Test
    @DisplayName("4 个整体转动部件出现在 /ce 分类树里（传动 3 + 加工 1）")
    fun wholeRotorsInComponentsCategory() {
        // 第 18 轮 P3 分类重构之后不再有自动生成的 `create:generated_components`（旧「传动部件」），
        // 4 件整体转动部件按真实业务链落在手写 categories.yml：
        // 水车/大水车/飞轮在传动（GearType 枚举 + 逐 tick 求解），粉碎轮在加工（ProcessingDriver.HANDLED）。
        // 合同没有放松：仍然要求"玩家在 /ce 分类里点得到"，而不是"某个文件里某个位置出现过"。
        val categories = section("categories.yml", "categories")
        val expected = linkedMapOf(
            "water_wheel" to "create:connected_kinetic",
            "large_water_wheel" to "create:connected_kinetic",
            "flywheel" to "create:connected_kinetic",
            "crushing_wheel" to "create:connected_processing",
        )
        assertEquals(
            wholeRotors.toSet(),
            expected.keys,
            "4 件整体转动部件必须逐件有明确归属（增删部件时同步本表，否则会出现没人分类的部件）",
        )

        fun sourceListOf(categoryId: String): List<String> {
            val cat = categories[categoryId] ?: fail("缺少分类 $categoryId")
            @Suppress("UNCHECKED_CAST")
            val source = cat["source"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            return source["list"] as List<String>
        }

        for ((id, categoryId) in expected) {
            assertTrue(
                "create:$id" in sourceListOf(categoryId),
                "create:$id 不在 $categoryId 里，玩家在 /ce 里就找不到这件",
            )
        }
        // 可达性：/ce 只展开被上级 `#引用` 的分类。分类存在但没人引用 = 玩家点不进去，
        // 和"没分类"对玩家来说是一样的，所以 root → connected → (kinetic | processing) 这条链必须通。
        val connected = sourceListOf("create:connected")
        for (categoryId in expected.values.toSet()) {
            assertTrue(
                "#$categoryId" in connected,
                "$categoryId 没有被 create:connected 引用，玩家在 /ce 里进不去",
            )
        }
        assertTrue("#create:connected" in sourceListOf("create:root"), "create:connected 没有被根分类引用")
    }
}
