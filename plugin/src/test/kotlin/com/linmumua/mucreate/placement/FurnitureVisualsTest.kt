package com.linmumua.mucreate.placement

import org.bukkit.block.BlockFace
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 放置预览的元素回退。
 *
 * 为什么要有回退：整体转动的部件（齿轮、传动杆、曲柄、轮子……）为避免与 模型 重影，
 * CE 家具里不再放 item_display。预览原先只读 CE 元素，读不到就退回"格心 + 按轴旋转"——
 * 对曲柄这种对接端朝 +Z 的模型是错的（预览横躺，放下后 模型 的曲柄却是竖的）。
 * 回退后预览仍显示手持物品的完整模型，姿态与去掉 item_display 前的 CE 姿态一致。
 *
 * @author linmumua
 */
class FurnitureVisualsTest {

    private val furnitureDir = listOf(
        File("../craftengine/create/configuration/furniture"),
        File("craftengine/create/configuration/furniture"),
    ).first { it.isDirectory }

    /** 真实家具配置：id（不含命名空间）→ 变体名 → 是否有 item_display。 */
    @Suppress("UNCHECKED_CAST")
    private val variantsWithDisplay: Map<String, Map<String, Boolean>> by lazy {
        val out = HashMap<String, Map<String, Boolean>>()
        furnitureDir.listFiles { f -> f.name.endsWith(".yml") }!!.forEach { f ->
            val root = Yaml().load<Map<String, Any?>>(f.readText(Charsets.UTF_8)) ?: return@forEach
            val furniture = root["furniture"] as? Map<String, Map<String, Any?>> ?: return@forEach
            for ((id, def) in furniture) {
                val vs = def["variants"] as Map<String, Map<String, Any?>>
                out[id.substringAfter(':')] = vs.mapValues { (_, v) ->
                    (v["elements"] as List<Map<String, Any?>>?).orEmpty().any { it["type"] == "item_display" }
                }
            }
        }
        out
    }

    @Test
    fun `回退表覆盖所有没有展示元素的传动件 且变体一一对应`() {
        // 表里每一项：家具真的没有 item_display（否则预览该读 CE 元素），并且每个变体都有回退姿态
        for ((id, _) in FurnitureVisuals.ROTOR_PREVIEW) {
            val vs = assertNotNull(variantsWithDisplay[id], "回退表里的 $id 在家具配置里不存在")
            for ((variant, hasDisplay) in vs) {
                assertTrue(!hasDisplay, "$id/$variant 有 item_display，却走了回退（预览会和 CE 外壳不一致）")
                assertNotNull(FurnitureVisuals.rotorElement(id, variant), "$id/$variant 缺回退姿态，预览会变空或姿态错")
            }
        }
        // 反过来：凡是没有任何 item_display 的家具都必须在表里，否则预览退回旧口径（曲柄会横躺）
        val missing = variantsWithDisplay.filter { (_, vs) -> vs.values.none { it } }.keys - FurnitureVisuals.ROTOR_PREVIEW.keys
        assertTrue(missing.isEmpty(), "这些家具没有展示元素，但预览没有回退姿态：$missing")
    }

    @Test
    fun `有展示元素时优先读 CE 元素 没有时才回退`() {
        val dataRoot = Files.createTempDirectory("fv").toFile()
        val dir = File(dataRoot, "CraftEngine/resources/create/configuration/furniture").apply { mkdirs() }
        File(dir, "t.yml").writeText(
            """
            furniture:
              create:gearbox:
                variants:
                  wall:
                    elements:
                      - type: item_display
                        item: create:gearbox
                        position: 0,0,0.5
                        rotation: 90,0,0
              create:cogwheel:
                variants:
                  wall:
                    hitboxes: []
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val gearbox = assertNotNull(FurnitureVisuals.element(dataRoot, "gearbox", "wall"))
        assertEquals(90f, gearbox.rx, "有 item_display 时姿态来自 CE 配置")

        // 齿轮没有元素：回退姿态 = 去掉 item_display 前的 CE 姿态（wall position 0,0,0.5 + 绕 X 90°）
        val cog = assertNotNull(FurnitureVisuals.element(dataRoot, "cogwheel", "wall"), "整体转动件预览不能变空")
        assertEquals(0.5, cog.pz, 1e-9)
        assertEquals(90f, cog.rx)

        // 既不在配置里、也不在回退表里：仍返回 null，让调用方退回旧口径
        assertNull(FurnitureVisuals.element(dataRoot, "not_a_part", "ground"))
        assertNull(FurnitureVisuals.rotorElement("cogwheel", "no_such_variant"))
    }

    @Test
    fun `回退姿态经 elementPose 后落在目标格中心`() {
        // 预览实体的世界位置要与放下后 模型的格心一致；ground 由 translation 抬半格（实体在格底）
        for (id in listOf("cogwheel", "hand_crank")) {
            for (face in listOf(BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
                val e = assertNotNull(FurnitureVisuals.rotorElement(id, "wall"))
                val pose = FurniturePlacementPlan.pose("wall", face.modX, 0, face.modZ, face, 0f)
                val p = FurniturePlacementPlan.elementPose(pose, e)
                assertEquals(face.modX + 0.5, p.x, 1e-9, "$id $face x")
                assertEquals(0.5, p.y, 1e-9, "$id $face y")
                assertEquals(face.modZ + 0.5, p.z, 1e-9, "$id $face z")
            }
            val g = assertNotNull(FurnitureVisuals.rotorElement(id, "ground"))
            val gp = FurniturePlacementPlan.elementPose(FurniturePlacementPlan.pose("ground", 3, 0, 4, BlockFace.UP, 0f), g)
            assertEquals(3.5, gp.x, 1e-9)
            assertEquals(0.5f, gp.ty, "ground：实体在格底面，translation 抬到格心")
            assertEquals(4.5, gp.z, 1e-9)
            val c = assertNotNull(FurnitureVisuals.rotorElement(id, "ceiling"))
            val cp = FurniturePlacementPlan.elementPose(FurniturePlacementPlan.pose("ceiling", 0, 5, 0, BlockFace.DOWN, 0f), c)
            // ceiling 原点在格顶面 y=6，position 下移半格 → 实体在格心 5.5，且不再靠 translation 抬
            assertEquals(5.5, cp.y, 1e-9, "$id ceiling y")
            assertEquals(0f, cp.ty, "$id ceiling 不应再带 translation")
        }
    }
}
