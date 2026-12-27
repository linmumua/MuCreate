package com.linmumua.mucreate.machine.logistics

import com.google.gson.JsonParser
import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 机械臂家具元素必须只承载**底座铜板**。
 *
 * ## 为什么这条要钉住
 *
 * CE 家具 `create:mechanical_arm` 的 `item_display` 元素曾引用物品 `create:mechanical_arm`，
 * 而它的模型是**整台手臂**（`models/block/mechanical_arm/item.json`：底座 + 两段臂 + 爪 + 齿轮）。
 * `display_transform: none` 下那是一台 1:1 的**静止整臂**浮在方块上方——玩家看到的
 * 「机械臂不会转」就是它，无论 [ArmAnimator] 把五个关节驱动得多好。
 *
 * 手臂本体由 [ArmAnimator] 的五个部件负责，但原版那块 16×6×16 的底座铜板不在这五个
 * partial 里（它是方块模型 `block.json` 里唯一的 `Base` 元素），所以家具元素改为承载
 * `create:mechanical_arm_plate` —— CE 只画底座板，关节全归插件。
 *
 * 这个测试在两种回退时失败：物品被改回 `create:mechanical_arm`，或 plate 的 `model.path`
 * 被指回整臂模型。落地 `translation.y` 也一并钉住，否则底座板会卡进地面或浮空。
 *
 * @author linmumua
 */
class MechanicalArmFurnitureTest {

    private fun configDir(kind: String) = listOf(
        File("../craftengine/create/configuration/$kind"),
        File("craftengine/create/configuration/$kind"),
    ).first { it.isDirectory }

    private fun modelsRoot() = listOf(
        File("../craftengine/create/resourcepack/assets/create/models"),
        File("craftengine/create/resourcepack/assets/create/models"),
    ).first { it.isDirectory }

    @Suppress("UNCHECKED_CAST")
    private fun furniture(id: String): Map<String, Any?> {
        configDir("furniture").listFiles { f -> f.name.endsWith(".yml") }!!.forEach { f ->
            val root = Yaml().load<Map<String, Any?>>(f.readText(Charsets.UTF_8)) ?: return@forEach
            val all = root["furniture"] as? Map<String, Map<String, Any?>> ?: return@forEach
            all[id]?.let { return it }
        }
        throw AssertionError("家具配置里找不到 $id")
    }

    @Suppress("UNCHECKED_CAST")
    private fun item(id: String): Map<String, Any?> {
        configDir("items").listFiles { f -> f.name.endsWith(".yml") }!!.forEach { f ->
            val root = Yaml().load<Map<String, Any?>>(f.readText(Charsets.UTF_8)) ?: return@forEach
            val all = root["items"] as? Map<String, Map<String, Any?>> ?: return@forEach
            all[id]?.let { return it }
        }
        throw AssertionError("物品配置里找不到 $id")
    }

    /** 家具 ground 变体的 item_display 元素（机械臂只有一个）。 */
    @Suppress("UNCHECKED_CAST")
    private fun groundElement(): Map<String, Any?> {
        val variants = furniture("create:mechanical_arm")["variants"] as Map<String, Map<String, Any?>>
        val ground = variants["ground"] ?: throw AssertionError("机械臂家具没有 ground 变体")
        val elements = ground["elements"] as List<Map<String, Any?>>
        val display = elements.filter { it["type"] == "item_display" }
        assertEquals(1, display.size, "机械臂 ground 变体应当只有 1 个 item_display（底座板）")
        return display[0]
    }

    @Test
    fun `家具元素承载底座板 而不是整台静止手臂`() {
        val el = groundElement()
        assertEquals(
            "create:mechanical_arm_plate", el["item"],
            "家具元素物品被改回去了：create:mechanical_arm 的模型是整台手臂，" +
                "会摆出一台永远不动的机械臂盖住 ArmAnimator 的五个关节",
        )
        // 承载物品必须是独立 id：若与 settings.item 相同，放置/掉落语义会退化成同一条链路
        assertEquals("none", el["display_transform"], "display_transform 必须是 none，否则模型会被 GUI 变换压扁")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `底座板模型是原版 block json 且只含 Base 一个元素`() {
        val model = item("create:mechanical_arm_plate")["model"] as Map<String, Any?>
        val path = model["path"] as String
        assertEquals("create:block/mechanical_arm/block", path, "底座板必须指向原版方块模型 block.json")

        val file = File(modelsRoot(), path.substringAfter(':') + ".json")
        assertTrue(file.isFile, "模型文件不存在: $file")
        // block.json 是 tab 缩进的 JSON，YAML 不接受 tab 作缩进，所以这里用 gson 读模型
        val doc = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
        val elements = doc.getAsJsonArray("elements").map { it.asJsonObject }
        assertEquals(1, elements.size, "block.json 应当只有 Base 一个元素；多于一个说明指错了模型（可能是整臂 item.json）")
        assertEquals("Base", elements[0].get("name").asString, "唯一元素必须是 Base 底座铜板")

        val from = elements[0].getAsJsonArray("from").map { it.asInt }
        val to = elements[0].getAsJsonArray("to").map { it.asInt }
        assertEquals(listOf(0, 0, 0), from, "底座板左下角应当是方块原点")
        assertEquals(listOf(16, 6, 16), to, "底座板是 16×6×16 的铜板")

    }

    @Test
    fun `底座板落地 translation y 与模型底面一致`() {
        // CE 口径：world = (模型像素 - 8) / 16 + translation，底面贴地 => ty = (8 - minY) / 16
        val el = groundElement()
        val ty = (el["translation"] as String).split(",")[1].trim().toDouble()
        val minY = 0.0 // block.json 的 Base 从 y=0 起
        assertEquals((8.0 - minY) / 16.0, ty, 1e-9,
            "translation.y 与底座板底面不匹配：底座板会卡进地面或浮空")
    }
}
